#!/usr/bin/env bash
# Outbound-only mail of the BMS server itself (SELF_HOSTING.md, "Outbound mail"; CORREO_PROPIO_DISENO.md), as root:
#   bms-mail apply             idempotent, not interactive: installs Postfix + OpenDKIM, applies the configuration, creates
#                              the DKIM key once (never regenerated, never printed), starts both. Exit 0 ready, 3 disabled
#                              by the owner (bms-mail disable), anything else a failure. Never touches server.env.
#   bms-mail enable | disable  apply (or stop both, keeping the key) and set MAIL_LOCAL_ENABLED in server.env, then
#                              systemctl try-restart bms.
#   bms-mail dns               the DNS records to publish (SPF, DKIM, DMARC) and the PTR to ask the provider for.
#   bms-mail check             what is still missing: SPF, DKIM, DMARC, PTR, outbound port 25, queue and bounces.
#   bms-mail test <address>    sends a short message from no-reply@<domain> with the local sendmail.
#   mail-relay.sh --install    installs this script as /usr/local/sbin/bms-mail (install.sh, update.sh).
#   sourced                    only the functions (scripts/ubuntu/tests/mail_relay_test.sh); nothing runs.
# Option --domain <name> goes before the subcommand and wins over the domain read from server.env / the Nginx site.
#
# Postfix listens on loopback only and accepts mail only from no-reply@<domain>; OpenDKIM signs; the delivery to other
# servers is direct on port 25 (the only port a mail server accepts from other servers), encrypted with STARTTLS when the
# destination offers it. Ports 587/465 are for a provider with an account (SMTP_* of server.env), not for this.
# Every value that reaches a file or a command is validated first, files are written with printf from pure functions into
# a temporary file and renamed, and nothing is ever evaluated.

# shellcheck disable=SC2015,SC2016 # `a && b || die` chains of validated values; $-text of main.cf and of the bash -c below is literal on purpose
# Sourced or run: the checks here never rely on the caller's locale (bms_ascii_match, LC_ALL=C on sort and sed).
# [[ =~ ]] with LC_ALL=C for this one test, whatever the caller's locale: [a-z], [0-9a-f] or [!-~] mean ASCII.
bms_ascii_match() { local LC_ALL=C; [[ $1 =~ $2 ]]; }

readonly BMS_MAIL_ENV_FILE=/etc/bms/server.env
readonly BMS_MAIL_STATE_DIR=/var/lib/bms/mail
readonly BMS_MAIL_STATE=$BMS_MAIL_STATE_DIR/state
readonly BMS_MAIL_DISABLED_MARK=$BMS_MAIL_STATE_DIR/disabled
# What the server may read (mode 644): /var/lib/bms is 700 and the service cannot enter it, so the status lives in the
# directory of its own that backup.sh also uses (755, root writes, never a link), like backup.json.
readonly BMS_MAIL_STATUS_DIR=/var/lib/bms-status
readonly BMS_MAIL_STATUS=$BMS_MAIL_STATUS_DIR/mail.json
readonly BMS_MAIL_POSTFIX_DIR=/etc/postfix
readonly BMS_MAIL_SENDERS=$BMS_MAIL_POSTFIX_DIR/bms-senders
readonly BMS_MAIL_FROM_CHECK=$BMS_MAIL_POSTFIX_DIR/bms-from-check
readonly BMS_MAIL_TRANSPORT=$BMS_MAIL_POSTFIX_DIR/bms-transport
readonly BMS_MAIL_OPENDKIM_CONF=/etc/opendkim.conf
readonly BMS_MAIL_OPENDKIM_DIR=/etc/opendkim
readonly BMS_MAIL_KEYTABLE=$BMS_MAIL_OPENDKIM_DIR/KeyTable
readonly BMS_MAIL_SIGNINGTABLE=$BMS_MAIL_OPENDKIM_DIR/SigningTable
readonly BMS_MAIL_KEYS_DIR=$BMS_MAIL_OPENDKIM_DIR/keys
readonly BMS_MAIL_DROPIN_DIR=/etc/systemd/system/opendkim.service.d
readonly BMS_MAIL_DROPIN=$BMS_MAIL_DROPIN_DIR/bms.conf
readonly BMS_MAIL_SOCKET_DIR=/var/spool/postfix/opendkim
readonly BMS_MAIL_NGINX_SITE=/etc/nginx/sites-available/bms
readonly BMS_MAIL_MIRROR_NGINX_LIB=/var/lib/bms/mirror/scripts/ubuntu/nginx-site.sh

# BEGIN validators (pure functions; scripts/ubuntu/tests/locale_test.sh runs them under several locales)
# A public DNS name in lower case: labels of letters, digits and inner hyphens, not only digits and dots, no final dot.
valid_domain() {
    local label labels
    (( ${#1} <= 240 )) && [[ $1 == *.* && $1 != *. ]] || return 1
    bms_ascii_match "$1" '^[a-z0-9.-]+$' && ! bms_ascii_match "$1" '^[0-9.]+$' || return 1
    IFS='.' read -r -a labels <<< "$1"
    for label in "${labels[@]}"; do
        (( ${#label} <= 63 )) && bms_ascii_match "$label" '^[a-z0-9]([a-z0-9-]*[a-z0-9])?$' || return 1
    done
}
# The only sender of the server's mail.
valid_mail_from() { valid_domain "$2" && [[ $1 == "no-reply@$2" ]]; }
valid_mail_selector() { bms_ascii_match "$1" '^bms[0-9]{6}$'; }
valid_mail_tls() { [[ $1 == may || $1 == encrypt ]]; }
valid_mail_bool() { [[ $1 == true || $1 == false ]]; }
# An address for `bms-mail test`: plain ASCII, one @, no spaces, quotes or shell characters.
valid_mail_address() { (( ${#1} <= 254 )) && bms_ascii_match "$1" '^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,190}$' && [[ $1 != *..* ]]; }
# END validators

# ── Pure generators (no system access; the tests run them) ──

# A literal domain as a POSIX regular expression: the dots (the only special character a domain has) escaped.
bms_mail_regex_escape() { local text=$1; printf '%s' "${text//./\\.}"; }

# The main.cf settings as "name=value" lines for `postconf -e`: [domain] [ipv6 true|false] [tls may|encrypt].
bms_mail_postconf_lines() {
    local domain=$1 ipv6=${2:-false} tls=${3:-may} protocols=ipv4
    valid_domain "$domain" && valid_mail_bool "$ipv6" && valid_mail_tls "$tls" || return 1
    [[ $ipv6 == true ]] && protocols=all
    printf '%s\n' \
        "myhostname=$domain" \
        'myorigin=$myhostname' \
        'mydestination=localhost' \
        'smtp_helo_name=$myhostname' \
        'inet_interfaces=loopback-only' \
        "inet_protocols=$protocols" \
        'mynetworks=127.0.0.0/8 [::1]/128' \
        'smtpd_relay_restrictions=permit_mynetworks, reject' \
        "smtpd_recipient_restrictions=check_sender_access regexp:$BMS_MAIL_SENDERS, reject" \
        "smtp_tls_security_level=$tls" \
        'smtp_tls_loglevel=1' \
        'smtp_tls_protocols=>=TLSv1.2' \
        'smtp_tls_mandatory_protocols=>=TLSv1.2' \
        'smtp_tls_CApath=/etc/ssl/certs' \
        'smtpd_tls_security_level=none' \
        'message_size_limit=5242880' \
        'smtpd_recipient_limit=5' \
        'anvil_rate_time_unit=3600s' \
        'smtpd_client_message_rate_limit=600' \
        'smtpd_client_event_limit_exceptions=' \
        'smtp_destination_concurrency_limit=2' \
        'default_destination_rate_delay=1s' \
        'maximal_queue_lifetime=2d' \
        'bounce_queue_lifetime=1d' \
        'authorized_submit_users=root' \
        'disable_vrfy_command=yes' \
        'smtpd_helo_required=yes' \
        'smtpd_milters=unix:opendkim/opendkim.sock' \
        'non_smtpd_milters=$smtpd_milters' \
        'milter_default_action=tempfail' \
        "transport_maps=regexp:$BMS_MAIL_TRANSPORT"
}

# master.cf changes, one per line: "<postconf flag> <argument>" (-Me a service, -Pe one of its -o parameters). The loopback
# smtp service and pickup (what `sendmail` feeds) hand their mail to bmscleanup, a cleanup service that rejects any From:
# other than no-reply@<domain>. [pickup type]: the type column of the pickup line of master.cf (unix on Debian and Ubuntu, fifo upstream).
bms_mail_master_lines() {
    local pickup=${1:-unix}
    [[ $pickup == unix || $pickup == fifo ]] || return 1
    printf '%s\n' \
        '-Me bmscleanup/unix=bmscleanup unix n - y - 0 cleanup' \
        "-Pe bmscleanup/unix/header_checks=regexp:$BMS_MAIL_FROM_CHECK" \
        '-Pe smtp/inet/cleanup_service_name=bmscleanup' \
        "-Pe pickup/$pickup/cleanup_service_name=bmscleanup"
}

# check_sender_access map: the envelope sender must be exactly no-reply@<domain>.
bms_mail_senders_map() {
    local domain=$1 escaped
    valid_domain "$domain" || return 1
    escaped=$(bms_mail_regex_escape "$domain")
    printf '# Managed by BMS (scripts/ubuntu/mail-relay.sh); apply rewrites this file.\n'
    printf '/^no-reply@%s$/ OK\n' "$escaped"
}

# header_checks of bmscleanup: exactly one From: and exactly no-reply@<domain>: alone, after a name without @ , ; : " < > before
# the <>, or after a name in quotes (without quotes, <>, or backslash). Any other From: (two addresses, a space before the colon...) is refused.
bms_mail_from_check_map() {
    local domain=$1 escaped
    valid_domain "$domain" || return 1
    escaped=$(bms_mail_regex_escape "$domain")
    printf '# Managed by BMS (scripts/ubuntu/mail-relay.sh); apply rewrites this file.\n'
    printf '/^From[[:space:]]*:[[:space:]]*([^<>@,;:"]*<no-reply@%s>|"[^"<>@\\]*"[[:space:]]*<no-reply@%s>|no-reply@%s)[[:space:]]*$/ OK\n' "$escaped" "$escaped" "$escaped"
    printf '/^From[[:space:]]*:/ REJECT The From header must be no-reply@%s\n' "$domain"
}

# transport_maps (regexp): everything addressed to the server's own domain (root, postmaster, no-reply: bounces could only loop
# against our own address, and there is no inbound mail) is dropped and never leaves for the Internet.
bms_mail_transport_map() {
    local escaped
    valid_domain "$1" || return 1
    escaped=$(bms_mail_regex_escape "$1")
    printf '# Managed by BMS (scripts/ubuntu/mail-relay.sh); apply rewrites this file.\n'
    printf '/@%s$/ discard:mail to this server is dropped\n' "$escaped"
}

# OpenDKIM signs only no-reply@<domain> (KeyTable + SigningTable refile:), never the other mail of the server.
bms_mail_opendkim_conf() {
    local domain=$1 selector=$2
    valid_domain "$domain" && valid_mail_selector "$selector" || return 1
    printf '%s\n' \
        '# Managed by BMS (scripts/ubuntu/mail-relay.sh); apply rewrites this file.' \
        'Syslog yes' \
        'UMask 007' \
        'Mode s' \
        "KeyTable $BMS_MAIL_KEYTABLE" \
        "SigningTable refile:$BMS_MAIL_SIGNINGTABLE" \
        'Canonicalization relaxed/simple' \
        'SignatureAlgorithm rsa-sha256' \
        'OversignHeaders From' \
        'InternalHosts 127.0.0.1, ::1' \
        "Socket local:$BMS_MAIL_SOCKET_DIR/opendkim.sock" \
        'PidFile /run/opendkim/opendkim.pid' \
        'UserID opendkim'
}

bms_mail_opendkim_keytable() {
    local domain=$1 selector=$2
    valid_domain "$domain" && valid_mail_selector "$selector" || return 1
    printf '%s._domainkey.%s %s:%s:%s/%s/%s.private\n' "$selector" "$domain" "$domain" "$selector" "$BMS_MAIL_KEYS_DIR" "$domain" "$selector"
}

bms_mail_opendkim_signingtable() {
    local domain=$1 selector=$2 escaped
    valid_domain "$domain" && valid_mail_selector "$selector" || return 1
    escaped=$(bms_mail_regex_escape "$domain")
    printf '^no-reply@%s$ %s._domainkey.%s\n' "$escaped" "$selector" "$domain"
}

# systemd drop-in: the unit of the package may start opendkim with -p local:/run/opendkim/... and that wins over opendkim.conf.
# ExecStart= is reset and opendkim reads only /etc/opendkim.conf; opendkim then daemonizes itself and writes PidFile, so the
# unit is forced to Type=forking with the same PIDFile whatever the package says (it works for a package that already says so
# and for one that says simple); RuntimeDirectory keeps /run/opendkim for the pid file.
bms_mail_opendkim_dropin() {
    printf '%s\n' \
        '# Managed by BMS (scripts/ubuntu/mail-relay.sh); apply rewrites this file.' \
        '[Service]' \
        'Type=forking' \
        'PIDFile=/run/opendkim/opendkim.pid' \
        'RuntimeDirectory=opendkim' \
        'ExecStart=' \
        "ExecStart=/usr/sbin/opendkim -x $BMS_MAIL_OPENDKIM_CONF"
}

# compatibility_level for main.cf: major.minor of [mail_version] from 3.6 on (the parameter does not exist before), else nothing.
bms_mail_compat_level() {
    local major minor
    bms_ascii_match "$1" '^[0-9]+\.[0-9]+(\.[0-9]+)?([-+].*)?$' || return 1
    major=${1%%.*}
    minor=${1#*.}
    minor=${minor%%[!0-9]*}
    (( major > 3 || (major == 3 && minor >= 6) )) || return 0
    printf '%s.%s\n' "$major" "$minor"
}

# A Postfix that was there before BMS and that we must not overwrite: prints why (and returns 0) when [inet_interfaces] is not
# loopback, [relayhost] is set or [mydestination] has anything but local names; [allowed...] are the host's own names that
# the Debian "Local only" setup also puts in mydestination.
bms_mail_foreign_postfix() {
    local interfaces=$1 relayhost=$2 destinations=$3 token allowed ok
    shift 3
    for token in ${interfaces//,/ }; do
        case "$token" in loopback-only | localhost | 127.0.0.1 | '[::1]' | ::1 | '[127.0.0.1]') ;; *) printf 'inet_interfaces=%s no es solo loopback\n' "$interfaces"; return 0 ;; esac
    done
    [[ -n ${interfaces// /} ]] || { printf 'inet_interfaces vacio\n'; return 0; }
    [[ -z ${relayhost// /} ]] || { printf 'relayhost=%s\n' "$relayhost"; return 0; }
    for token in ${destinations//,/ }; do
        ok=false
        for allowed in localhost localhost.localdomain '$myhostname' 'localhost.$mydomain' "$@"; do
            [[ -n $allowed && $token == "$allowed" ]] && ok=true
        done
        [[ $ok == true ]] || { printf 'mydestination=%s\n' "$destinations"; return 0; }
    done
    return 1
}

# The value of the DKIM TXT record for a base64 public key (one line, the panel format).
bms_mail_dkim_value() {
    bms_ascii_match "$1" '^[A-Za-z0-9+/]+=*$' || return 1
    printf 'v=DKIM1; k=rsa; p=%s' "$1"
}

# A TXT value as BIND wants it: quoted strings of at most 255 characters, separated by a space.
bms_mail_txt_chunks() {
    local value=$1 out='' index
    for (( index = 0; index < ${#value}; index += 255 )); do
        out+="\"${value:index:255}\" "
    done
    printf '%s\n' "${out% }"
}

# A TXT answer of dig (quoted strings, possibly several per record) as plain text, one record per line.
bms_mail_txt_join() { sed -e 's/" "//g' -e 's/^"//' -e 's/"$//'; }

# The records in [text] (one per line) that start with [prefix].
bms_mail_txt_with() { local line; while IFS= read -r line; do [[ $line == "$1"* ]] && printf '%s\n' "$line"; done <<< "$2"; return 0; }

# An SPF record that also authorises [ip]: ip4:<ip> after v=spf1 and, as the design recommends while testing, ~all in place of -all.
bms_mail_spf_merge() {
    local spf=$1 ip=$2
    bms_ascii_match "$ip" '^[0-9]{1,3}(\.[0-9]{1,3}){3}$' && [[ $spf == 'v=spf1'* ]] || return 1
    if [[ " $spf " != *" ip4:$ip "* && " $spf " != *" ip4:$ip/32 "* ]]; then
        spf="v=spf1 ip4:$ip${spf#v=spf1}"
    fi
    [[ $spf == *' -all' ]] && spf="${spf% -all} ~all"
    printf '%s\n' "$spf"
}

# A private, loopback or shared-space IPv4 (the server is behind NAT).
bms_mail_is_private_ip() {
    local a b
    IFS=. read -r a b _ _ <<< "$1"
    bms_ascii_match "$1" '^[0-9]{1,3}(\.[0-9]{1,3}){3}$' || return 1
    (( a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31) || (a == 169 && b == 254) || (a == 100 && b >= 64 && b <= 127) ))
}

# A name with two labels or fewer is probably the apex of a domain that already has corporate mail.
bms_mail_is_apex() { local dots=${1//[^.]/}; (( ${#dots} <= 1 )); }

# Lines of a log (stdin) that say status=bounced.
bms_mail_count_bounced() {
    awk 'index($0, "status=bounced") { n++ } END { print n + 0 }'
}

# The status the server reads: only fixed words and numbers. [mode] local|none; the checks ok|missing|warn|unknown.
bms_mail_status_json() {
    local mode=$1 from=$2 selector=$3 spf=$4 dkim=$5 dmarc=$6 ptr=$7 port25=$8 queue=$9 bounced=${10} now=${11} item
    [[ $mode == local || $mode == none ]] || mode=none
    for item in spf dkim dmarc ptr port25; do
        case "${!item}" in ok | missing | warn) ;; *) printf -v "$item" '%s' unknown ;; esac
    done
    bms_ascii_match "$queue" '^[0-9]{1,9}$' || queue=0
    bms_ascii_match "$bounced" '^[0-9]{1,9}$' || bounced=0
    bms_ascii_match "$selector" '^bms[0-9]{6}$' || selector=
    bms_ascii_match "$from" '^no-reply@[a-z0-9.-]{1,240}$' || from=
    printf '{"checkedAt":"%s","mode":"%s","from":"%s","selector":"%s","spf":"%s","dkim":"%s","dmarc":"%s","ptr":"%s","port25":"%s","queue":%s,"bounced24h":%s}\n' \
        "$now" "$mode" "$from" "$selector" "$spf" "$dkim" "$dmarc" "$ptr" "$port25" "$queue" "$bounced"
}

# ── Lookups (replaceable in the tests) ──

# DNS through a public resolver, as install.sh does: bms_mail_dig <TXT|A|MX|-x> <name>; short answers, one per line.
bms_mail_dig() {
    command -v dig >/dev/null 2>&1 || return 0
    if [[ $1 == -x ]]; then
        dig @1.1.1.1 +time=5 +tries=2 +short -x "$2" 2>/dev/null
    else
        dig @1.1.1.1 +time=5 +tries=2 +short "$2" "$1" 2>/dev/null
    fi
}

# The first line a server says when we connect to its port 25 (8 s at most); QUIT is sent, nothing else.
bms_mail_smtp_banner() {
    timeout 8 bash -c 'exec 3<>"/dev/tcp/$0/25" || exit 1; read -r -t 8 line <&3 || exit 1; printf "QUIT\r\n" >&3; printf "%s\n" "$line"' "$1" 2>/dev/null
}

# The source address of the default route (not what the Internet sees when the server is behind NAT).
bms_mail_egress_ip() { ip -4 route get 1.1.1.1 2>/dev/null | awk '{ for (i = 1; i < NF; i++) if ($i == "src") { print $(i + 1); exit } }'; }

# The base64 public key of the local DKIM key (the private key is read, never printed).
bms_mail_local_pubkey() { openssl pkey -in "$BMS_MAIL_KEYS_DIR/$1/$2.private" -pubout -outform DER 2>/dev/null | base64 -w0; }

bms_mail_queue_count() { postqueue -j 2>/dev/null | wc -l; }

# status=bounced of the last 24 h in the journal of Postfix (0 when there is no journal).
bms_mail_bounced_24h() {
    local log
    command -v journalctl >/dev/null 2>&1 && log=$(journalctl -u 'postfix*' --since -24h --no-pager -q 2>/dev/null) || { printf '0\n'; return 0; }
    bms_mail_count_bounced <<< "$log"
}

# The IPv4 this server sends from: the source of the default route when it is public, else nothing (NAT or no route).
bms_mail_public_ip() {
    local egress
    egress=$(bms_mail_egress_ip)
    bms_ascii_match "$egress" '^[0-9]{1,3}(\.[0-9]{1,3}){3}$' && ! bms_mail_is_private_ip "$egress" && printf '%s\n' "$egress"
    return 0
}

# ── check / dns (read-only; lookups through the functions above) ──

bms_mail_say() { printf '%-5s %s\n' "$1" "$2"; }

# The domain's A record (the public address the records must name).
bms_mail_domain_ip() { bms_mail_dig A "$1" | LC_ALL=C awk '$0 ~ /^[0-9.]+$/ { print; exit }'; }

# Prints one line per check (OK / FALTA / AVISO) and leaves the answers in BMS_MAIL_RESULT (spf, dkim, dmarc, ptr, port25,
# queue, bounced). [domain] [selector] [local public key, base64].
bms_mail_check_report() {
    local domain=$1 selector=$2 pubkey=$3 ip a_ip egress txt spf published dkim_txt dkim_p ptr ptr_name mx banner queue bounced
    declare -gA BMS_MAIL_RESULT
    BMS_MAIL_RESULT=([spf]=unknown [dkim]=unknown [dmarc]=unknown [ptr]=unknown [port25]=unknown [queue]=0 [bounced]=0)
    a_ip=$(bms_mail_domain_ip "$domain")
    if [[ -z $a_ip ]]; then
        bms_mail_say FALTA "DNS: $domain no tiene registro A publico; los demas puntos no se pueden verificar."
        return 0
    fi
    ip=$a_ip
    egress=$(bms_mail_egress_ip)
    if [[ -n $egress ]] && bms_mail_is_private_ip "$egress"; then
        bms_mail_say AVISO "IP de salida $egress es privada (NAT): no se puede verificar que sea la que ve Internet; se usa la del registro A ($ip)."
    elif [[ -n $(bms_mail_public_ip) ]]; then
        ip=$(bms_mail_public_ip)
        if [[ $ip != "$a_ip" ]]; then
            bms_mail_say AVISO "El registro A de $domain ($a_ip) no coincide con la IP publica de salida de este servidor ($ip); SPF y PTR se comprueban con $ip."
        fi
    fi
    # SPF
    txt=$(bms_mail_dig TXT "$domain" | bms_mail_txt_join)
    spf=$(bms_mail_txt_with 'v=spf1' "$txt")
    if [[ -z $spf ]]; then
        BMS_MAIL_RESULT[spf]=missing
        bms_mail_say FALTA "SPF: no hay TXT v=spf1 en $domain (sudo bms-mail dns lo imprime)."
    elif (( $(wc -l <<< "$spf") > 1 )); then
        BMS_MAIL_RESULT[spf]=missing
        bms_mail_say FALTA "SPF: hay mas de un v=spf1 en $domain; solo se permite uno."
    elif [[ " $spf " == *" ip4:$ip "* || " $spf " == *" ip4:$ip/32 "* ]]; then
        BMS_MAIL_RESULT[spf]=ok
        bms_mail_say OK "SPF: $domain autoriza ip4:$ip."
    else
        BMS_MAIL_RESULT[spf]=missing
        bms_mail_say FALTA "SPF: el registro de $domain no incluye ip4:$ip (sudo bms-mail dns dice como completarlo)."
    fi
    # DKIM: the published p= must be the local public key.
    dkim_txt=$(bms_mail_dig TXT "$selector._domainkey.$domain" | bms_mail_txt_join)
    dkim_p=$(bms_mail_txt_with 'v=DKIM1' "$dkim_txt" | head -n 1 | LC_ALL=C tr -d ' ;' | LC_ALL=C sed -n 's/.*p=\([A-Za-z0-9+/=]*\).*/\1/p')
    if [[ -z $dkim_txt ]]; then
        BMS_MAIL_RESULT[dkim]=missing
        bms_mail_say FALTA "DKIM: no hay TXT en $selector._domainkey.$domain."
    elif [[ -z $pubkey ]]; then
        BMS_MAIL_RESULT[dkim]=warn
        bms_mail_say AVISO "DKIM: hay un registro publicado, pero no se pudo leer la clave local para compararlo."
    elif [[ $dkim_p == "$pubkey" ]]; then
        BMS_MAIL_RESULT[dkim]=ok
        bms_mail_say OK "DKIM: $selector._domainkey.$domain coincide con la clave del servidor."
    else
        BMS_MAIL_RESULT[dkim]=missing
        bms_mail_say FALTA "DKIM: el registro publicado en $selector._domainkey.$domain no coincide con la clave del servidor."
    fi
    # DMARC
    published=$(bms_mail_dig TXT "_dmarc.$domain" | bms_mail_txt_join)
    if [[ -n $(bms_mail_txt_with 'v=DMARC1' "$published") ]]; then
        BMS_MAIL_RESULT[dmarc]=ok
        bms_mail_say OK "DMARC: _dmarc.$domain publicado."
    else
        BMS_MAIL_RESULT[dmarc]=missing
        bms_mail_say FALTA "DMARC: no hay TXT v=DMARC1 en _dmarc.$domain."
    fi
    # PTR and forward-confirmed reverse DNS
    ptr_name=$(bms_mail_dig -x "$ip" | head -n 1)
    ptr_name=${ptr_name%.}
    if [[ -z $ptr_name ]]; then
        BMS_MAIL_RESULT[ptr]=missing
        bms_mail_say FALTA "PTR: $ip no tiene DNS inverso; pidele al proveedor del servidor que apunte a $domain."
    elif [[ $ptr_name == "$domain" && $ip != "$a_ip" ]]; then
        BMS_MAIL_RESULT[ptr]=warn
        bms_mail_say AVISO "PTR: $ip -> $domain, pero el A de $domain es $a_ip, no $ip (falla la verificacion inversa)."
    elif [[ $ptr_name == "$domain" ]]; then
        BMS_MAIL_RESULT[ptr]=ok
        bms_mail_say OK "PTR: $ip -> $domain, y el A de $domain es $ip (FCrDNS)."
    else
        BMS_MAIL_RESULT[ptr]=missing
        bms_mail_say FALTA "PTR: $ip apunta a $ptr_name, no a $domain."
    fi
    # Outbound port 25: banner of the first MX of gmail.com and QUIT; nothing is sent.
    mx=$(bms_mail_dig MX gmail.com | LC_ALL=C sort -n | awk 'NR == 1 { sub(/\.$/, "", $2); print $2 }')
    if ! bms_ascii_match "$mx" '^[a-z0-9.-]+$'; then
        BMS_MAIL_RESULT[port25]=warn
        bms_mail_say AVISO "Puerto 25: no se pudo consultar el MX de gmail.com."
    else
        banner=$(bms_mail_smtp_banner "$mx" || true)
        if [[ $banner == 220* ]]; then
            BMS_MAIL_RESULT[port25]=ok
            bms_mail_say OK "Puerto 25 de salida: $mx contesta 220."
        else
            BMS_MAIL_RESULT[port25]=missing
            bms_mail_say FALTA "Puerto 25 de salida: sin conexion a $mx (el proveedor lo bloquea; pidele que lo abra, o usa SMTP_* con su servicio en el 587)."
        fi
    fi
    # Queue and recent bounces
    queue=$(bms_mail_queue_count)
    bounced=$(bms_mail_bounced_24h)
    BMS_MAIL_RESULT[queue]=${queue//[^0-9]/}
    BMS_MAIL_RESULT[bounced]=${bounced//[^0-9]/}
    if (( ${BMS_MAIL_RESULT[queue]:-0} > 0 )); then
        bms_mail_say AVISO "Cola: ${BMS_MAIL_RESULT[queue]} mensaje(s) esperando (sudo postqueue -p; sudo journalctl -u 'postfix*' -n 50)."
    else
        bms_mail_say OK 'Cola: vacia.'
    fi
    if (( ${BMS_MAIL_RESULT[bounced]:-0} > 0 )); then
        bms_mail_say AVISO "Rebotes: ${BMS_MAIL_RESULT[bounced]} en las ultimas 24 h (sudo journalctl -u 'postfix*' --since -24h | grep status=bounced)."
    else
        bms_mail_say OK 'Rebotes: ninguno en las ultimas 24 h.'
    fi
}

# The records to publish. [domain] [selector] [base64 public key]
bms_mail_dns_report() {
    local domain=$1 selector=$2 pubkey=$3 ip txt existing value
    local a_ip
    a_ip=$(bms_mail_domain_ip "$domain")
    ip=$(bms_mail_public_ip)
    if [[ -z $ip ]]; then
        ip=$a_ip
    elif [[ -n $a_ip && $ip != "$a_ip" ]]; then
        printf 'AVISO: el registro A de %s (%s) no coincide con la IP publica de salida de este servidor (%s); SPF y PTR usan %s. Corrige el A o revisa la ruta de salida.\n' "$domain" "$a_ip" "$ip" "$ip"
    fi
    if [[ -z $ip ]]; then
        printf 'AVISO: %s no tiene registro A publico todavia; sustituye <IP> por la IPv4 publica de este servidor.\n' "$domain"
        ip='<IP>'
    fi
    if bms_mail_is_apex "$domain"; then
        printf 'AVISO: %s parece el dominio raiz; si ya recibe correo corporativo (Workspace, Microsoft 365), usa un subdominio dedicado (por ejemplo bms.%s).\n' "$domain" "$domain"
    fi
    printf '\nRegistros DNS para el correo del servidor (TXT en el panel del dominio):\n\n'
    txt=$(bms_mail_dig TXT "$domain" | bms_mail_txt_join)
    existing=$(bms_mail_txt_with 'v=spf1' "$txt" | head -n 1)
    if [[ -n $existing && $ip != '<IP>' ]]; then
        printf 'SPF: ya existe uno en %s (solo se permite uno): no crees otro. Cambialo por\n  %s.  TXT  "%s"\n  (se anade ip4:%s; ~all en lugar de -all mientras pruebas).\n' \
            "$domain" "$domain" "$(bms_mail_spf_merge "$existing" "$ip")" "$ip"
    else
        printf 'SPF:\n  %s.  TXT  "v=spf1 ip4:%s -all"\n' "$domain" "$ip"
    fi
    if value=$(bms_mail_dkim_value "$pubkey"); then
        printf 'DKIM (una linea, formato de panel):\n  %s._domainkey.%s.  TXT  "%s"\n' "$selector" "$domain" "$value"
        printf 'DKIM (en trozos de 255, formato BIND):\n  %s._domainkey.%s.  TXT  %s\n' "$selector" "$domain" "$(bms_mail_txt_chunks "$value")"
    else
        printf 'DKIM: no se pudo leer la clave publica local (ejecuta sudo bms-mail apply).\n'
    fi
    printf 'DMARC:\n  _dmarc.%s.  TXT  "v=DMARC1; p=quarantine; adkim=s; aspf=s"\n' "$domain"
    printf 'PTR (pidelo al proveedor del servidor):\n  %s -> %s\n' "$ip" "$domain"
    printf 'Si el proveedor bloquea el puerto 25 de salida, pidele que lo abra, o configura SMTP_* con su servicio en el 587.\n'
    printf 'Despues: sudo bms-mail check\n'
}

# ── System (root only; the tests never call these) ──

bms_mail_die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# KEY=value from server.env (no shell evaluation).
bms_mail_env_value() {
    [[ -r $BMS_MAIL_ENV_FILE ]] || return 0
    awk -F= -v key="$1" '$1 == key { sub(/^[^=]*=/, ""); print; exit }' "$BMS_MAIL_ENV_FILE"
}

# Sets KEY=value in server.env (replaced or appended, written to a temporary file and renamed, mode 600).
bms_mail_set_env() {
    local key=$1 value=$2 tmp
    [[ -f $BMS_MAIL_ENV_FILE ]] || bms_mail_die "No se encontro $BMS_MAIL_ENV_FILE."
    bms_ascii_match "$key" '^MAIL_LOCAL_[A-Z]+$' && bms_ascii_match "$value" '^[a-z@.0-9-]*$' || bms_mail_die 'Valor de server.env no valido.'
    tmp=$(mktemp -- "$BMS_MAIL_ENV_FILE.XXXXXX") || return 1
    awk -F= -v key="$key" -v value="$value" '$1 == key { print key "=" value; seen = 1; next } { print } END { if (!seen) print key "=" value }' \
        "$BMS_MAIL_ENV_FILE" > "$tmp" && chmod 600 "$tmp" && chown root:root "$tmp" && mv -f -- "$tmp" "$BMS_MAIL_ENV_FILE" || { rm -f -- "$tmp"; return 1; }
}

# The domain: --domain, else BMS_PUBLIC_BASE_URL of server.env, else the Nginx site of BMS.
bms_mail_resolve_domain() {
    local domain=${BMS_MAIL_ARG_DOMAIN:-} url lib script_dir
    if [[ -z $domain ]]; then
        url=$(bms_mail_env_value BMS_PUBLIC_BASE_URL)
        domain=${url#*://}
        domain=${domain%%/*}
        domain=${domain%%:*}
    fi
    if [[ -z $domain && -f $BMS_MAIL_NGINX_SITE ]]; then
        script_dir=$(dirname -- "$(realpath -e -- "${BASH_SOURCE[0]}")")
        for lib in "$script_dir/nginx-site.sh" "$BMS_MAIL_MIRROR_NGINX_LIB"; do
            [[ -f $lib ]] || continue
            # shellcheck disable=SC1090 # the library is the one of this release (next to this script or in the root mirror)
            domain=$(source "$lib" && bms_nginx_site_params "$BMS_MAIL_NGINX_SITE" | awk '{ print $2 }') || domain=
            [[ -z $domain ]] || break
        done
    fi
    valid_domain "$domain" || return 1
    printf '%s\n' "$domain"
}

bms_mail_state_value() { [[ -r $BMS_MAIL_STATE ]] && awk -F= -v key="$1" '$1 == key { print $2; exit }' "$BMS_MAIL_STATE"; return 0; }

# Writes stdin to [dest] (mode, owner:group): a temporary file in its directory, then a rename.
bms_mail_install_file() {
    local dest=$1 mode=$2 owner=$3 tmp
    tmp=$(mktemp -- "$dest.XXXXXX") || return 1
    if cat > "$tmp" && chmod "$mode" "$tmp" && chown "$owner" "$tmp" && mv -f -- "$tmp" "$dest"; then return 0; fi
    rm -f -- "$tmp"
    return 1
}

# Writes generated text to [dest]: the generator runs first into a variable, so its failure is seen (a pipe would hide it).
# [dest] [mode] [owner:group] [text]
bms_mail_write_generated() {
    local dest=$1 mode=$2 owner=$3 content=$4
    [[ -n $content ]] || return 1
    printf '%s\n' "$content" | bms_mail_install_file "$dest" "$mode" "$owner"
}

# A digest of everything apply sets, to reload only when something changed.
bms_mail_fingerprint() {
    {
        postconf -n 2>/dev/null
        postconf -M 2>/dev/null
        cat -- "$BMS_MAIL_SENDERS" "$BMS_MAIL_FROM_CHECK" "$BMS_MAIL_TRANSPORT" "$BMS_MAIL_OPENDKIM_CONF" "$BMS_MAIL_KEYTABLE" "$BMS_MAIL_SIGNINGTABLE" "$BMS_MAIL_DROPIN" 2>/dev/null
    } | sha256sum | awk '{ print $1 }'
}

bms_mail_ensure_packages() {
    local domain=$1 package status missing=()
    for package in postfix opendkim opendkim-tools bind9-dnsutils; do
        status=$(dpkg-query -W -f='${Status}' "$package" 2>/dev/null) || status=missing
        [[ $status == 'install ok installed' ]] || missing+=("$package")
    done
    (( ${#missing[@]} > 0 )) || return 0
    printf 'Instalando %s...\n' "${missing[*]}"
    printf '%s\n' 'postfix postfix/main_mailer_type select Local only' "postfix postfix/mailname string $domain" | debconf-set-selections || return 1
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${missing[@]}" ||
        { apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${missing[@]}"; }
}

# The selector: the one of the state, else the one of an existing key, else bms<YYYYMM> of today.
bms_mail_selector() {
    local domain=$1 selector key
    selector=$(bms_mail_state_value selector)
    if ! valid_mail_selector "$selector"; then
        selector=
        for key in "$BMS_MAIL_KEYS_DIR/$domain"/bms??????.private; do
            [[ -f $key ]] || continue
            selector=${key##*/}
            selector=${selector%.private}
        done
    fi
    valid_mail_selector "$selector" || selector=bms$(date -u +%Y%m)
    printf '%s\n' "$selector"
}

# Creates the key only when it does not exist: owner opendkim, directory 750, file 600. Never printed, never replaced.
bms_mail_ensure_key() {
    local domain=$1 selector=$2 dir=$BMS_MAIL_KEYS_DIR/$1 key
    key=$dir/$selector.private
    install -d -m 750 -o root -g opendkim "$BMS_MAIL_OPENDKIM_DIR" "$BMS_MAIL_KEYS_DIR" || return 1
    install -d -m 700 -o opendkim -g opendkim "$dir" || return 1
    if [[ ! -e $key ]]; then
        printf 'Generando la clave DKIM (RSA 2048) de %s...\n' "$domain"
        opendkim-genkey -b 2048 -d "$domain" -s "$selector" -D "$dir" || return 1
        rm -f -- "$dir/$selector.txt"
    fi
    chown opendkim:opendkim "$key" && chmod 600 "$key" && chmod 700 "$dir"
}

bms_mail_write_status() {
    local mode=$1 from=$2 selector=$3 spf=${4:-unknown} dkim=${5:-unknown} dmarc=${6:-unknown} ptr=${7:-unknown} port25=${8:-unknown} queue=${9:-0} bounced=${10:-0}
    [[ -L $BMS_MAIL_STATUS_DIR ]] && return 1
    install -d -m 755 -- "$BMS_MAIL_STATUS_DIR" || return 1
    bms_mail_status_json "$mode" "$from" "$selector" "$spf" "$dkim" "$dmarc" "$ptr" "$port25" "$queue" "$bounced" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" |
        bms_mail_install_file "$BMS_MAIL_STATUS" 644 root:root
}

bms_mail_require_root() { [[ $EUID -eq 0 ]] || { printf 'Debe ejecutarse como root.\n' >&2; exit 1; }; }

# The settings of server.env, validated: domain, from, ipv6, tls (sets BMS_MAIL_DOMAIN, _FROM, _IPV6, _TLS).
bms_mail_load_settings() {
    local from
    BMS_MAIL_DOMAIN=$(bms_mail_resolve_domain) || bms_mail_die 'No se pudo determinar un dominio valido (BMS_PUBLIC_BASE_URL, el sitio de Nginx o --domain).'
    BMS_MAIL_FROM=no-reply@$BMS_MAIL_DOMAIN
    from=$(bms_mail_env_value MAIL_LOCAL_FROM)
    [[ -z $from ]] || valid_mail_from "$from" "$BMS_MAIL_DOMAIN" || bms_mail_die "MAIL_LOCAL_FROM debe ser $BMS_MAIL_FROM."
    BMS_MAIL_IPV6=$(bms_mail_env_value MAIL_LOCAL_IPV6)
    BMS_MAIL_IPV6=${BMS_MAIL_IPV6:-false}
    valid_mail_bool "$BMS_MAIL_IPV6" || bms_mail_die 'MAIL_LOCAL_IPV6 debe ser true o false.'
    BMS_MAIL_TLS=$(bms_mail_env_value MAIL_LOCAL_TLS)
    BMS_MAIL_TLS=${BMS_MAIL_TLS:-may}
    valid_mail_tls "$BMS_MAIL_TLS" || bms_mail_die 'MAIL_LOCAL_TLS debe ser may o encrypt.'
}

# apply failed: services that were not running before this apply are stopped and disabled again (set by bms_mail_apply).
BMS_MAIL_ROLLBACK=()
bms_mail_apply_trap() {
    local status=$?
    trap - EXIT
    if (( status != 0 && ${#BMS_MAIL_ROLLBACK[@]} > 0 )); then
        printf 'AVISO: apply fallo; se detienen y deshabilitan: %s.\n' "${BMS_MAIL_ROLLBACK[*]}" >&2
        systemctl disable --now "${BMS_MAIL_ROLLBACK[@]}" >/dev/null 2>&1 || true
    fi
    exit "$status"
}

# Waits up to 10 s for the socket that Postfix uses to reach OpenDKIM.
bms_mail_wait_socket() {
    local tries
    for (( tries = 0; tries < 20; tries++ )); do
        [[ -S $BMS_MAIL_SOCKET_DIR/opendkim.sock ]] && return 0
        sleep 0.5
    done
    return 1
}

bms_mail_apply() {
    local before after selector line flag arg group_added=false net_before net_after pickup compat version foreign service
    bms_mail_require_root
    [[ ! -e $BMS_MAIL_DISABLED_MARK ]] || { printf 'El correo propio esta desactivado (bms-mail enable lo activa).\n'; return 3; }
    bms_mail_load_settings
    selector=$(bms_mail_selector "$BMS_MAIL_DOMAIN")
    # A Postfix that was there before BMS (no state of ours) is never overwritten when it is not a loopback-only one.
    if [[ -z $(bms_mail_state_value domain) ]] && [[ $(dpkg-query -W -f='${Status}' postfix 2>/dev/null) == 'install ok installed' ]]; then
        if foreign=$(bms_mail_foreign_postfix "$(postconf -h inet_interfaces 2>/dev/null)" "$(postconf -h relayhost 2>/dev/null)" "$(postconf -h mydestination 2>/dev/null)" \
            "$(hostname -f 2>/dev/null || true)" "$(hostname -s 2>/dev/null || true)" "$(postconf -h myhostname 2>/dev/null)"); then
            bms_mail_die "Ya hay un Postfix configurado en este servidor ($foreign); BMS no lo sobrescribe. Revisalo o usa SMTP_* con un proveedor."
        fi
    fi
    for service in postfix opendkim; do
        systemctl is-active --quiet "$service" 2>/dev/null || BMS_MAIL_ROLLBACK+=("$service")
    done
    trap bms_mail_apply_trap EXIT
    bms_mail_ensure_packages "$BMS_MAIL_DOMAIN" || bms_mail_die 'No se pudieron instalar postfix y opendkim.'
    before=$(bms_mail_fingerprint)
    bms_mail_ensure_key "$BMS_MAIL_DOMAIN" "$selector" || bms_mail_die 'No se pudo preparar la clave DKIM.'
    [[ " $(id -nG postfix) " == *" opendkim "* ]] || { usermod -aG opendkim postfix && group_added=true; }
    install -d -m 750 -o opendkim -g opendkim "$BMS_MAIL_SOCKET_DIR" || bms_mail_die 'No se pudo crear la carpeta del socket de OpenDKIM.'
    bms_mail_write_generated "$BMS_MAIL_OPENDKIM_CONF" 644 root:root "$(bms_mail_opendkim_conf "$BMS_MAIL_DOMAIN" "$selector")" || bms_mail_die 'No se pudo escribir opendkim.conf.'
    bms_mail_write_generated "$BMS_MAIL_KEYTABLE" 640 root:opendkim "$(bms_mail_opendkim_keytable "$BMS_MAIL_DOMAIN" "$selector")" || bms_mail_die 'No se pudo escribir KeyTable.'
    bms_mail_write_generated "$BMS_MAIL_SIGNINGTABLE" 640 root:opendkim "$(bms_mail_opendkim_signingtable "$BMS_MAIL_DOMAIN" "$selector")" || bms_mail_die 'No se pudo escribir SigningTable.'
    install -d -m 755 -o root -g root "$BMS_MAIL_DROPIN_DIR" || bms_mail_die 'No se pudo crear el drop-in de systemd.'
    bms_mail_write_generated "$BMS_MAIL_DROPIN" 644 root:root "$(bms_mail_opendkim_dropin)" || bms_mail_die 'No se pudo escribir el drop-in de systemd.'
    bms_mail_write_generated "$BMS_MAIL_SENDERS" 644 root:root "$(bms_mail_senders_map "$BMS_MAIL_DOMAIN")" || bms_mail_die 'No se pudo escribir bms-senders.'
    bms_mail_write_generated "$BMS_MAIL_FROM_CHECK" 644 root:root "$(bms_mail_from_check_map "$BMS_MAIL_DOMAIN")" || bms_mail_die 'No se pudo escribir bms-from-check.'
    bms_mail_write_generated "$BMS_MAIL_TRANSPORT" 644 root:root "$(bms_mail_transport_map "$BMS_MAIL_DOMAIN")" || bms_mail_die 'No se pudo escribir bms-transport.'
    net_before=$(postconf -h inet_protocols inet_interfaces 2>/dev/null || true)
    while IFS= read -r line; do
        postconf -e -- "$line" || bms_mail_die "postconf -e fallo: ${line%%=*}"
    done < <(bms_mail_postconf_lines "$BMS_MAIL_DOMAIN" "$BMS_MAIL_IPV6" "$BMS_MAIL_TLS")
    net_after=$(postconf -h inet_protocols inet_interfaces 2>/dev/null || true)
    # compatibility_level: only set when it is absent, to the installed version (3.6 on), so the logs do not warn.
    if [[ -z $(postconf -n compatibility_level 2>/dev/null) ]]; then
        version=$(postconf -d -h mail_version 2>/dev/null || true)
        compat=$(bms_mail_compat_level "$version" || true)
        [[ -z $compat ]] || postconf -e -- "compatibility_level=$compat" || bms_mail_die 'postconf -e fallo: compatibility_level'
    fi
    pickup=$(postconf -M 2>/dev/null | awk '$1 ~ /^pickup\/(unix|fifo)$/ { sub(/^pickup\//, "", $1); print $1; exit }')
    while IFS= read -r line; do
        flag=${line%% *}
        arg=${line#* }
        postconf "$flag" "$arg" || bms_mail_die "postconf $flag fallo."
    done < <(bms_mail_master_lines "${pickup:-unix}")
    opendkim -n -x "$BMS_MAIL_OPENDKIM_CONF" >/dev/null || bms_mail_die 'opendkim.conf no es valido (opendkim -n).'
    postfix check || bms_mail_die 'postfix check fallo; no se recarga.'
    after=$(bms_mail_fingerprint)
    systemctl daemon-reload || bms_mail_die 'systemctl daemon-reload fallo.'
    systemctl enable opendkim postfix >/dev/null 2>&1 || bms_mail_die 'No se pudo habilitar opendkim y postfix.'
    if [[ $before != "$after" ]] || ! systemctl is-active --quiet opendkim; then systemctl restart opendkim || bms_mail_die 'opendkim no arranco.'; fi
    bms_mail_wait_socket || bms_mail_die "opendkim arranco pero no creo el socket $BMS_MAIL_SOCKET_DIR/opendkim.sock (revisa: systemctl cat opendkim; journalctl -u opendkim)."
    if [[ $group_added == true || $net_before != "$net_after" ]] || ! systemctl is-active --quiet postfix; then
        systemctl restart postfix || bms_mail_die 'postfix no arranco.'
    elif [[ $before != "$after" ]]; then
        systemctl reload postfix || bms_mail_die 'postfix no recargo.'
    fi
    install -d -m 700 -o root -g root /var/lib/bms "$BMS_MAIL_STATE_DIR"
    printf 'domain=%s\nselector=%s\n' "$BMS_MAIL_DOMAIN" "$selector" | bms_mail_install_file "$BMS_MAIL_STATE" 600 root:root || bms_mail_die 'No se pudo escribir el estado.'
    trap - EXIT
    bms_mail_write_status local "$BMS_MAIL_FROM" "$selector" || printf 'AVISO: no se pudo escribir %s.\n' "$BMS_MAIL_STATUS" >&2
    printf 'Correo local listo: %s (solo sale desde %s).\n' "$BMS_MAIL_DOMAIN" "$BMS_MAIL_FROM"
}

bms_mail_enable() {
    local smtp_host
    bms_mail_require_root
    smtp_host=$(bms_mail_env_value SMTP_HOST)
    [[ -z $smtp_host ]] || bms_mail_die 'SMTP_HOST tiene valor: el SMTP externo tiene prioridad. Vacialo en server.env para usar el correo propio.'
    rm -f -- "$BMS_MAIL_DISABLED_MARK"
    bms_mail_apply
    bms_mail_set_env MAIL_LOCAL_ENABLED true
    systemctl try-restart bms
    printf 'MAIL_LOCAL_ENABLED=true; bms reiniciado. Siguiente: sudo bms-mail dns y sudo bms-mail check.\n'
}

bms_mail_disable() {
    bms_mail_require_root
    install -d -m 700 -o root -g root /var/lib/bms "$BMS_MAIL_STATE_DIR"
    : > "$BMS_MAIL_DISABLED_MARK"
    systemctl disable --now postfix opendkim >/dev/null 2>&1 || true
    # The drop-in goes away with the service: enable writes it again.
    if [[ -e $BMS_MAIL_DROPIN ]]; then
        rm -f -- "$BMS_MAIL_DROPIN"
        rmdir -- "$BMS_MAIL_DROPIN_DIR" 2>/dev/null || true
        systemctl daemon-reload >/dev/null 2>&1 || true
    fi
    bms_mail_set_env MAIL_LOCAL_ENABLED false
    bms_mail_write_status none '' "$(bms_mail_state_value selector)" || true
    systemctl try-restart bms
    printf 'Correo propio desactivado (la clave DKIM y la configuracion se conservan).\n'
}

# State of an applied installation: domain and selector, or exits.
bms_mail_need_state() {
    BMS_MAIL_DOMAIN=$(bms_mail_state_value domain)
    BMS_MAIL_SELECTOR=$(bms_mail_state_value selector)
    valid_domain "$BMS_MAIL_DOMAIN" && valid_mail_selector "$BMS_MAIL_SELECTOR" || bms_mail_die 'El correo propio no esta aplicado todavia: sudo bms-mail apply.'
}

bms_mail_dns() {
    bms_mail_require_root
    bms_mail_need_state
    bms_mail_dns_report "$BMS_MAIL_DOMAIN" "$BMS_MAIL_SELECTOR" "$(bms_mail_local_pubkey "$BMS_MAIL_DOMAIN" "$BMS_MAIL_SELECTOR")"
}

bms_mail_check() {
    local report missing
    bms_mail_require_root
    bms_mail_need_state
    report=$(mktemp) || return 1
    bms_mail_check_report "$BMS_MAIL_DOMAIN" "$BMS_MAIL_SELECTOR" "$(bms_mail_local_pubkey "$BMS_MAIL_DOMAIN" "$BMS_MAIL_SELECTOR")" > "$report"
    cat -- "$report"
    missing=$(grep -c '^FALTA' "$report" || true)
    rm -f -- "$report"
    bms_mail_write_status local "no-reply@$BMS_MAIL_DOMAIN" "$BMS_MAIL_SELECTOR" "${BMS_MAIL_RESULT[spf]:-unknown}" "${BMS_MAIL_RESULT[dkim]:-unknown}" \
        "${BMS_MAIL_RESULT[dmarc]:-unknown}" "${BMS_MAIL_RESULT[ptr]:-unknown}" "${BMS_MAIL_RESULT[port25]:-unknown}" "${BMS_MAIL_RESULT[queue]:-0}" "${BMS_MAIL_RESULT[bounced]:-0}" ||
        printf 'AVISO: no se pudo escribir %s.\n' "$BMS_MAIL_STATUS" >&2
    (( missing == 0 ))
}

bms_mail_test() {
    local to=$1
    bms_mail_require_root
    valid_mail_address "$to" || bms_mail_die 'Direccion de destino no valida.'
    bms_mail_need_state
    printf 'From: no-reply@%s\nTo: %s\nSubject: Prueba de correo de BMS\nAuto-Submitted: auto-generated\n\nEste mensaje lo envio sudo bms-mail test desde %s.\n' \
        "$BMS_MAIL_DOMAIN" "$to" "$BMS_MAIL_DOMAIN" | sendmail -i -f "no-reply@$BMS_MAIL_DOMAIN" -- "$to"
    printf "Enviado a la cola. Mira: sudo postqueue -p; sudo journalctl -u 'postfix*' -n 20\n"
}

bms_mail_install() {
    install -o root -g root -m 755 "$1" /usr/local/sbin/bms-mail
    printf 'Instalado /usr/local/sbin/bms-mail (apply, enable, disable, dns, check, test).\n'
}

bms_mail_main() {
    BMS_MAIL_ARG_DOMAIN=''
    if [[ ${1:-} == --domain ]]; then
        [[ $# -ge 2 ]] || bms_mail_die '--domain requiere un valor.'
        BMS_MAIL_ARG_DOMAIN=$2
        valid_domain "$BMS_MAIL_ARG_DOMAIN" || bms_mail_die 'Dominio no valido (minusculas, sin punto final).'
        shift 2
    fi
    case "${1:-}" in
        apply) bms_mail_apply ;;
        enable) bms_mail_enable ;;
        disable) bms_mail_disable ;;
        dns) bms_mail_dns ;;
        check) bms_mail_check ;;
        test) [[ $# -eq 2 ]] || bms_mail_die 'Uso: bms-mail test <correo>'; bms_mail_test "$2" ;;
        *) printf 'Uso: bms-mail [--domain <dominio>] apply | enable | disable | dns | check | test <correo>\n' >&2; exit 2 ;;
    esac
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    set -Eeuo pipefail
    umask 077
    # Locale (scripts/ubuntu/tests/locale_test.sh): with the server's LANG (en_US.UTF-8 and others) bracket ranges such as
    # [!-~] or [a-z], sort orders and case conversions do not mean plain ASCII. Everything below runs as in C for ASCII while
    # text stays UTF-8 (plain C when C.UTF-8 is missing); the exact ASCII checks also set LC_ALL=C themselves (bms_ascii_match).
    if [[ $(LC_ALL=C.UTF-8 locale charmap 2>/dev/null) == UTF-8 ]]; then export LC_ALL=C.UTF-8; else export LC_ALL=C; fi
    unset LANGUAGE
    if [[ ${1:-} == --install ]]; then
        [[ $EUID -eq 0 ]] || { printf 'Debe ejecutarse como root.\n' >&2; exit 1; }
        bms_mail_install "$(realpath -e -- "${BASH_SOURCE[0]}")"
        exit 0
    fi
    bms_mail_main "$@"
fi
