#!/usr/bin/env bash
# Update an existing BMS Ubuntu installation created by install.sh.
#
# Order (SELF_HOSTING.md section 15): build and test first (as the build user, nothing on the server changes if it
# fails); then a pg_dump of the control and company databases (root-only, kept with the other backups); then the
# service stops, the configuration, PostgreSQL roles and migrations are brought up to date and the new release is
# started. Every installed module and extension package is recompiled against the new Core before the stop
# (--packages-from-release: from the release tree, with their new versions) and installed after the binaries are in
# place; a package that does not compile stops the update with the service still running. If anything fails from the
# stop on, or the new release does not answer, the previous binaries, unit settings and role memberships come back
# automatically and the service starts again; restoring the databases is only offered (the commands are printed), never
# automatic; the package folders and the package rows the update itself changed (server_modules, server_extensions) do
# come back.
if [ -z "${BASH_VERSION:-}" ]; then
    if command -v bash >/dev/null 2>&1 && [ -f "$0" ]; then
        exec bash -- "$0" "$@"
    fi
    printf '%s\n' 'Este actualizador requiere Bash. Ejecuta: sudo bash update.sh' >&2
    exit 1
fi

set -Eeuo pipefail
set +x
umask 077
# Locale (scripts/ubuntu/tests/locale_test.sh): with the server's LANG (en_US.UTF-8 and others) bracket ranges such as
# [!-~] or [a-z], sort orders and case conversions do not mean plain ASCII. Everything below runs as in C for ASCII while
# text stays UTF-8 (plain C when C.UTF-8 is missing); the exact ASCII checks also set LC_ALL=C themselves (bms_ascii_match).
if [[ $(LC_ALL=C.UTF-8 locale charmap 2>/dev/null) == UTF-8 ]]; then export LC_ALL=C.UTF-8; else export LC_ALL=C; fi
unset LANGUAGE

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
warn() { printf 'AVISO: %s\n' "$*" >&2; }
# The tests inject failures into the role move with BMS_TEST_FAIL_AT (db-roles.sh); a real run never does.
[[ -z ${BMS_TEST_FAIL_AT:-} ]] || die 'BMS_TEST_FAIL_AT es solo para las pruebas.'

# BEGIN validators (pure functions: preflight.sh runs them through --self-test, scripts/ubuntu/tests/locale_test.sh under
# several locales). Every exact ASCII check goes through bms_ascii_match, so it does not depend on the locale at all.
# [[ =~ ]] with LC_ALL=C for this one test, whatever the caller's locale: [a-z], [0-9a-f] or [!-~] mean ASCII.
bms_ascii_match() { local LC_ALL=C; [[ $1 =~ $2 ]]; }
valid_sha() { bms_ascii_match "$1" '^[0-9a-f]{40}$'; }
valid_git_ref() { bms_ascii_match "$1" '^[a-zA-Z0-9][a-zA-Z0-9._/-]*$' && [[ $1 != *..* ]]; }
valid_database_name() { bms_ascii_match "$1" '^[a-z][a-z0-9_]{0,62}$'; }
valid_role_name() { valid_database_name "$1" && [[ $1 != pg_* && $1 != postgres ]]; }
valid_build_user() { bms_ascii_match "$1" '^[a-z][a-z0-9-]{0,31}$' && [[ $1 != root ]]; }
# Packages (CRM_EXTENSION_API.md C0.9): the values of server_modules, server_extensions and the unsigned authorizations are data
# from a database the service writes; nothing of it is used before it passes these.
valid_package_id() { bms_ascii_match "$1" '^[a-z][a-z0-9_]{0,62}$'; }
valid_package_version() { bms_ascii_match "$1" '^[0-9]+\.[0-9]+\.[0-9]+$'; }
valid_sha256() { bms_ascii_match "$1" '^[0-9a-f]{64}$'; }
# The same rules as PackageRebuildCli (RebuildPlan.read): a plan that root accepts and the CLI rejects would stop the whole update
# with the generic "code 2" of the CLI instead of a concrete message in step 0.
# One path segment as the CLI's PathPart allows it, never "." or ".."; a path is one or more of them separated by "/".
bms_path_segment_ok() { bms_ascii_match "$1" '^[A-Za-z0-9._-]+$' && [[ $1 != . && $1 != .. ]]; }
bms_package_path_ok() {
    local path=$1 segment
    [[ -n $path && $path != /* && $path != */ ]] || return 1
    while IFS= read -r segment; do bms_path_segment_ok "$segment" || return 1; done < <(printf '%s\n' "${path//\//$'\n'}")
}
# https://codeload.github.com/<owner>/<repo>/zip/<40 hex>; owner and repository as the CLI's NamePart: a letter or digit first, then
# letters, digits, ".", "_" or "-", at most 100 characters (never "." or ".." as a whole).
valid_module_package_url() { bms_ascii_match "$1" '^https://codeload\.github\.com/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/zip/[0-9a-f]{40}$' && [[ $1 != *..* ]]; }
# https://github.com/<owner>/<repo>/tree/<40 hex>/<path of the extension folder>: at most 500 characters, a path of segments without
# "." or "..".
valid_extension_source_url() {
    bms_ascii_match "$1" '^https://github\.com/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/tree/[0-9a-f]{40}/([A-Za-z0-9._/-]{1,300})$' || return 1
    (( ${#1} <= 500 )) && bms_package_path_ok "${BASH_REMATCH[1]}"
}
# The extension's own folder is the last part of its source URL, and its id (the CLI checks it too).
extension_source_url_ends_in_id() { [[ ${1##*/} == "$2" ]]; }
# The provisioning password goes into a pgpass line: printable ASCII without ":" or "\", at least 16 characters.
valid_provisioner_password() { bms_ascii_match "$1" '^[!-~]{16,}$' && [[ $1 != *:* && $1 != *\\* ]]; }
generate_provisioner_password() { openssl rand -hex 32; }

# jdbc:postgresql://host:port/database -> "host port"
db_host_port() {
    local url=$1 rest host port
    rest=${url#jdbc:postgresql://}
    rest=${rest%%/*}
    host=${rest%%:*}
    port=5432
    [[ $rest == *:* ]] && port=${rest##*:}
    bms_ascii_match "$host" '^[A-Za-z0-9.-]+$' && bms_ascii_match "$port" '^[0-9]{1,5}$' || return 1
    printf '%s %s\n' "$host" "$port"
}

# Migrations of [dir] (V###__*.sql) in version order, from number [min] on; the order is byte order in any locale.
sorted_migrations() {
    LC_ALL=C find "$1" -maxdepth 1 -type f -name 'V[0-9][0-9][0-9]__*.sql' | LC_ALL=C sort |
        LC_ALL=C awk -F/ -v min="${2:-0}" '{ n = substr($NF, 2, 3) + 0; if (n >= min) print }'
}

# A copy of [src] into [dest] that cannot hang or be steered by what is at [src]: a link is not followed (nofollow), a FIFO or a
# device is not waited on (nonblock, and a time limit as the last resort), at most [max] bytes are read, and what comes out must
# be a regular file of [dest]. The service user and the build user own the places these files come from and can swap a
# regular file for a FIFO between a check and the open. Arguments: src dest max-bytes.
bms_safe_copy() {
    local src=$1 dest=$2 max=$3 blocks
    blocks=$(( max / 1048576 + 1 ))
    ( umask 077; timeout 300 dd if="$src" of="$dest" bs=1M count="$blocks" iflag=nofollow,nonblock status=none 2>/dev/null ) || return 1
    [[ -f $dest && ! -L $dest ]] && (( $(stat -c %s -- "$dest") <= max ))
}

# What preflight.sh checks with `bash update.sh --self-test`: the validators above give the expected answers in the
# locale this runs in. Prints PASS/FAIL per check; returns 1 if any fails. Changes nothing.
validators_self_test() {
    local failures=0 password dir expected actual
    check() {
        if "${@:3}"; then actual=si; else actual=no; fi
        if [[ $actual == "$2" ]]; then printf 'PASS validador: %s\n' "$1"; else printf 'FAIL validador: %s (esperado %s)\n' "$1" "$2"; failures=$((failures + 1)); fi
    }
    if command -v openssl >/dev/null 2>&1; then password=$(generate_provisioner_password); else password=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef; fi
    check 'contrasena generada (64 hex)' si valid_provisioner_password "$password"
    check 'contrasena ASCII imprimible' si valid_provisioner_password 'Abc!def#ghi%jkl&mno~'
    check 'contrasena corta' no valid_provisioner_password 'abc123'
    check 'contrasena con letra no ASCII' no valid_provisioner_password 'contraseña-larga-123456'
    check 'contrasena con dos puntos' no valid_provisioner_password 'con:dos-puntos-123456'
    check 'contrasena con barra invertida' no valid_provisioner_password 'con\barra-invertida-1'
    check 'contrasena con espacio' no valid_provisioner_password 'con espacio 1234567890'
    check 'rol bms_provisioner' si valid_role_name bms_provisioner
    check 'rol con mayuscula' no valid_role_name Bms_app
    check 'rol con letra no ASCII' no valid_role_name josé
    check 'rol reservado pg_' no valid_role_name pg_read
    check 'usuario de compilacion' si valid_build_user bms-build
    check 'id de paquete' si valid_package_id crm_meta
    check 'id de paquete con punto y coma' no valid_package_id 'crm;drop'
    check 'id de paquete con mayuscula o acento' no valid_package_id Crmé
    check 'version de paquete' si valid_package_version 0.33.1
    check 'version de paquete con sufijo' no valid_package_version 1.0.0-rc1
    check 'sha256 de 64 hex' si valid_sha256 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
    check 'sha256 corto' no valid_sha256 0123456789abcdef
    check 'url de modulo (codeload)' si valid_module_package_url https://codeload.github.com/alexcalbri/BMS/zip/0123456789abcdef0123456789abcdef01234567
    check 'url de modulo de otro servidor' no valid_module_package_url https://evil.example.com/alexcalbri/BMS/zip/0123456789abcdef0123456789abcdef01234567
    check 'url de modulo con una rama en lugar del commit' no valid_module_package_url https://codeload.github.com/alexcalbri/BMS/zip/master
    check 'url de modulo con dueno "."' no valid_module_package_url https://codeload.github.com/./BMS/zip/0123456789abcdef0123456789abcdef01234567
    check 'url de extension con repositorio que empieza por "."' no valid_extension_source_url https://github.com/alexcalbri/.x/tree/0123456789abcdef0123456789abcdef01234567/extensions/meta
    check 'url de extension (github tree)' si valid_extension_source_url https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/meta
    check 'url de extension con ..' no valid_extension_source_url https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/../meta
    check 'url de extension con segmento "."' no valid_extension_source_url https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/./meta
    check 'url de extension con segmento vacio' no valid_extension_source_url https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions//meta
    check 'url de extension que termina en su id' si extension_source_url_ends_in_id https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/meta meta
    check 'url de extension que no termina en su id' no extension_source_url_ends_in_id https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/meta otra
    check 'ruta del catalogo' si bms_package_path_ok catalogo/modulos
    check 'ruta del catalogo con segmento "."' no bms_package_path_ok modules/./x
    check 'ruta del catalogo con ..' no bms_package_path_ok modules/../x
    check 'url de extension con espacio' no valid_extension_source_url 'https://github.com/alexcalbri/BMS/tree/0123456789abcdef0123456789abcdef01234567/extensions/me ta'
    check 'commit de 40 hex' si valid_sha 0123456789abcdef0123456789abcdef01234567
    check 'commit con mayusculas' no valid_sha 0123456789ABCDEF0123456789abcdef01234567
    check 'referencia master' si valid_git_ref master
    check 'referencia con letra no ASCII' no valid_git_ref ramá
    check 'servidor de DB_URL' si db_host_port jdbc:postgresql://127.0.0.1:5432/bms_control
    check 'servidor de DB_URL no ASCII' no db_host_port jdbc:postgresql://séver:5432/bms_control
    dir=$(mktemp -d)
    : > "$dir/V010__a.sql"; : > "$dir/V010__A.sql"; : > "$dir/V002__b.sql"; : > "$dir/V001__z.sql"; : > "$dir/V1__no.sql"
    expected="$dir/V002__b.sql $dir/V010__A.sql $dir/V010__a.sql"
    actual=$(sorted_migrations "$dir" 2 | paste -sd ' ')
    rm -rf -- "$dir"
    if [[ $actual == "$expected" ]]; then printf 'PASS validador: orden de migraciones\n'
    else printf 'FAIL validador: orden de migraciones (%s)\n' "${actual//$dir\//}"; failures=$((failures + 1)); fi
    check_swap_rule_self_test || failures=$((failures + 1))
    unset -f check
    (( failures == 0 ))
}
# END validators

# BEGIN swap-rule (pure functions: preflight.sh, update.sh --self-test and scripts/ubuntu/tests/swap_rule_test.sh run them
# on a meminfo file and a free-space figure; needs bms_ascii_match from the validators block)
# The owner's rule (CRM_EXTENSION_API.md C0.10): swap = 2 x RAM. The Gradle build of a release with many packages
# triggered an OOM that killed the tmux scope while update.sh was running, so the swap is sized from the real RAM and not
# from a fixed figure. Free space needed for a temporary swap file: the missing swap plus 2 GiB of margin.
BMS_SWAP_MARGIN_KB=2097152

# A kB figure of a meminfo file (MemTotal or SwapTotal), digits only; fails when it is missing or not a number.
bms_meminfo_kb() {
    local value
    value=$(LC_ALL=C awk -v key="$2:" '$1 == key && $3 == "kB" { print $2; exit }' "$1" 2>/dev/null) || return 1
    bms_ascii_match "$value" '^[0-9]{1,15}$' || return 1
    printf '%s\n' "$value"
}

# Free kB on the file system that holds [path] (the swap file goes in /var/lib/bms).
bms_swap_avail_kb() {
    local value
    value=$(LC_ALL=C df --output=avail -k -- "$1" 2>/dev/null | LC_ALL=C awk 'NR == 2 { print $1 }') || return 1
    bms_ascii_match "$value" '^[0-9]{1,15}$' || return 1
    printf '%s\n' "$value"
}

# What the rule asks for, given a meminfo file and the free kB for the swap file: "ok" (swap already >= 2 x RAM),
# "create <MiB>" (the missing swap, rounded up, fits with the margin) or "nospace <MiB>". Fails on unreadable input.
bms_swap_decision() {
    local meminfo=$1 avail_kb=$2 mem swap need mib
    bms_ascii_match "$avail_kb" '^[0-9]{1,15}$' || return 1
    mem=$(bms_meminfo_kb "$meminfo" MemTotal) || return 1
    swap=$(bms_meminfo_kb "$meminfo" SwapTotal) || return 1
    (( mem > 0 )) || return 1
    need=$((2 * mem - swap))
    if (( need <= 0 )); then
        printf 'ok\n'
        return 0
    fi
    mib=$(((need + 1023) / 1024))
    if (( avail_kb >= need + BMS_SWAP_MARGIN_KB )); then printf 'create %s\n' "$mib"; else printf 'nospace %s\n' "$mib"; fi
}

# The decision as a report line for preflight.sh and update.sh --rehearse: "STATUS|text" (PASS, WARN or FAIL). Reads nothing
# but its arguments; creates nothing.
bms_swap_verdict() {
    local meminfo=$1 avail_kb=$2 decision action mib mem swap
    decision=$(bms_swap_decision "$meminfo" "$avail_kb") || { printf 'FAIL|no se pudo calcular la regla 2xRAM (MemTotal, SwapTotal o el espacio libre no se leyeron)\n'; return 0; }
    mem=$(bms_meminfo_kb "$meminfo" MemTotal)
    swap=$(bms_meminfo_kb "$meminfo" SwapTotal)
    read -r action mib <<< "$decision"
    case $action in
        ok) printf 'PASS|swap %s MiB con %s MiB de RAM: cumple la regla del dueno (swap = 2xRAM)\n' "$((swap / 1024))" "$((mem / 1024))" ;;
        create) printf 'WARN|swap %s MiB con %s MiB de RAM: update.sh creara %s MiB temporales (regla del dueno: swap = 2xRAM)\n' "$((swap / 1024))" "$((mem / 1024))" "$mib" ;;
        *) printf 'FAIL|faltan %s MiB de swap para la regla 2xRAM y no hay disco libre (hacen falta %s MiB libres en /var/lib/bms, con 2 GiB de margen, y hay %s MiB)\n' "$mib" "$((mib + BMS_SWAP_MARGIN_KB / 1024))" "$((avail_kb / 1024))" ;;
    esac
}

# Part of --self-test: the rule gives the expected answers on a meminfo of the VPS (3.9 GB, no swap) and its variants.
check_swap_rule_self_test() {
    local dir actual status=0 file
    dir=$(mktemp -d) || return 1
    file=$dir/meminfo
    printf 'MemTotal:        4096000 kB\nMemFree:          100000 kB\nSwapTotal:             0 kB\n' > "$file"
    swap_case() {
        actual=$(bms_swap_decision "$file" "$2" 2>/dev/null) || actual=error
        if [[ $actual == "$3" ]]; then printf 'PASS validador: swap %s\n' "$1"; else printf 'FAIL validador: swap %s (esperado %s, obtenido %s)\n' "$1" "$3" "$actual"; status=1; fi
    }
    swap_case 'sin swap en 4096000 kB pide 8000 MiB' 20000000 'create 8000'
    swap_case 'sin disco suficiente' 9000000 'nospace 8000'
    printf 'MemTotal:        4096000 kB\nSwapTotal:       8192000 kB\n' > "$file"
    swap_case '2xRAM ya cubierto' 0 ok
    printf 'MemTotal:        4096000 kB\nSwapTotal:       4000000 kB\n' > "$file"
    swap_case 'swap parcial: pide el resto redondeado hacia arriba' 20000000 'create 4094'
    printf 'MemTotal: abc kB\n' > "$file"
    swap_case 'meminfo ilegible' 20000000 error
    rm -rf -- "$dir"
    return "$status"
}
# END swap-rule

if [[ ${1:-} == --self-test ]]; then
    validators_self_test
    exit
fi

ask() {
    local value
    read -r -p "$2 [$3]: " value </dev/tty
    printf -v "$1" '%s' "${value:-$3}"
}

# Git as the service user, on the reference copy of the source. No automatic gc, maintenance or fsmonitor daemon: they would
# stay running (detached) after the command, as processes of the service user that outlive the stop and the rollback (M1).
GIT_SOURCE_FLAGS=(-c gc.auto=0 -c gc.autoDetach=false -c maintenance.auto=false -c core.fsmonitor=false -c core.hooksPath=/dev/null)
git_source() {
    runuser -u bms -- git "${GIT_SOURCE_FLAGS[@]}" -C "$SOURCE_DIR" "$@"
}
# /opt/bms/source is only a reference copy. Only called after STAGE=done (a network hang must never keep the service down): the fetch has a
# time limit (BMS_SOURCE_FETCH_TIMEOUT seconds, default 120, and git drops a connection below 1000 B/s for 30 s). Returns the status of the
# fetch; the caller only warns.
git_source_fetch() {
    local limit=${BMS_SOURCE_FETCH_TIMEOUT:-120}
    bms_ascii_match "$limit" '^[0-9]{1,6}$' || limit=120
    timeout --kill-after=10 "$limit" runuser -u bms -- git "${GIT_SOURCE_FLAGS[@]}" -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=30 \
        -C "$SOURCE_DIR" fetch --tags --prune origin
}

[[ $EUID -eq 0 ]] || die 'Ejecuta con sudo bash update.sh.'

# Modo no interactivo (lo usa bms-core-update): sin preguntas, commit exacto y destino fijos.
NON_INTERACTIVE=false
ARG_COMMIT=''
ARG_TARGET=''
ARG_REF=''
HARDEN_HOST=false
REHEARSE=false
PACKAGES_FROM_RELEASE=false
while (( $# > 0 )); do
    case "$1" in
        --rehearse) REHEARSE=true; shift ;;
        --packages-from-release) PACKAGES_FROM_RELEASE=true; shift ;;
        --ref) [[ $# -ge 2 ]] || die '--ref requiere un valor.'; ARG_REF=$2; shift 2 ;;
        --non-interactive) NON_INTERACTIVE=true; shift ;;
        --commit) [[ $# -ge 2 ]] || die '--commit requiere un valor.'; ARG_COMMIT=$2; shift 2 ;;
        --target) [[ $# -ge 2 ]] || die '--target requiere un valor.'; ARG_TARGET=$2; shift 2 ;;
        --harden-host) HARDEN_HOST=true; shift ;;
        *) die "Argumento desconocido: $1" ;;
    esac
done
# The stand-in of the rehearsal's package compilation is for the tests of --rehearse only, never for a real update.
[[ -z ${BMS_REHEARSE_PACKAGES_CLI:-} || $REHEARSE == true ]] || die 'BMS_REHEARSE_PACKAGES_CLI es solo para --rehearse (pruebas).'
# Se reconstruyen para el re-exec bajo flock.
SCRIPT_ARGS=()
if [[ $REHEARSE == true ]]; then
    # The rehearsal of the PostgreSQL work (rehearse.sh): nothing is built, stopped or changed.
    [[ $NON_INTERACTIVE == false && $HARDEN_HOST == false && -z $ARG_COMMIT && -z $ARG_TARGET ]] ||
        die '--rehearse no se combina con --non-interactive, --commit, --target ni --harden-host.'
    if [[ -n $ARG_REF ]]; then
        valid_git_ref "$ARG_REF" || die 'Referencia Git invalida.'
        SCRIPT_ARGS=(--rehearse --ref "$ARG_REF")
    else
        [[ -r /dev/tty ]] || die 'Se necesita una terminal interactiva o --ref <rama, etiqueta o commit>.'
        SCRIPT_ARGS=(--rehearse)
    fi
elif [[ $NON_INTERACTIVE == true ]]; then
    [[ -z $ARG_REF ]] || die '--ref solo se usa con --rehearse.'
    valid_sha "$ARG_COMMIT" || die '--commit debe ser un sha completo de 40 caracteres hexadecimales.'
    case "$ARG_TARGET" in
        server|webapp|ambos) ;;
        *) die '--target debe ser server, webapp o ambos.' ;;
    esac
    [[ $HARDEN_HOST == false ]] || die '--harden-host solo se usa en modo interactivo.'
    SCRIPT_ARGS=(--non-interactive --commit "$ARG_COMMIT" --target "$ARG_TARGET")
else
    [[ -z $ARG_REF ]] || die '--ref solo se usa con --rehearse.'
    [[ -z $ARG_COMMIT && -z $ARG_TARGET ]] || die '--commit y --target solo se usan con --non-interactive.'
    [[ -r /dev/tty ]] || die 'Se necesita una terminal interactiva; usa ssh -t.'
    [[ $HARDEN_HOST == false ]] || SCRIPT_ARGS=(--harden-host)
fi

# --packages-from-release: the packages are compiled from the release tree (their new versions) instead of the same version they
# have now (CRM_EXTENSION_API.md C0.9). It goes along to the re-exec under the lock with the rest.
[[ $PACKAGES_FROM_RELEASE != true ]] || SCRIPT_ARGS+=(--packages-from-release)

# One install or update at a time (install.sh takes the same lock): the script runs again under flock,
# which holds the lock until it ends.
# -o keeps the lock out of child processes, so a Gradle daemon left running cannot keep it held.
readonly MAINTENANCE_LOCK_FILE=/run/bms-maintenance.lock
readonly MAINTENANCE_LOCK_BUSY=75
if [[ ${BMS_MAINTENANCE_LOCKED:-} != 1 ]]; then
    [[ -f $0 ]] || die 'Descarga update.sh y ejecutalo como archivo: sudo bash update.sh'
    command -v flock >/dev/null 2>&1 || die 'No se encontro flock (paquete util-linux).'
    lock_status=0
    flock -n -o -E "$MAINTENANCE_LOCK_BUSY" "$MAINTENANCE_LOCK_FILE" \
        env BMS_MAINTENANCE_LOCKED=1 bash -- "$0" ${SCRIPT_ARGS[@]+"${SCRIPT_ARGS[@]}"} || lock_status=$?
    (( lock_status != MAINTENANCE_LOCK_BUSY )) || die 'Ya hay una instalacion o actualizacion de BMS en curso. Espera a que termine.'
    exit "$lock_status"
fi

readonly APP_DIR=/opt/bms
readonly SOURCE_DIR=$APP_DIR/source
readonly APP_RUNTIME_DIR=$APP_DIR/app
readonly WEB_RUNTIME_DIR=$APP_DIR/web
# Verdadero si la ruta, ya resuelta (sin enlaces), y cada directorio hasta / son de root y no son
# escribibles por grupo ni otros (los directorios con sticky bit tipo /tmp tampoco sirven).
is_root_private() {
    local path info
    path=$(realpath -e -- "$1") || return 1
    while :; do
        info=$(stat -c '%u %a' -- "$path") || return 1
        [[ ${info%% *} == 0 ]] || return 1
        (( (8#${info##* } & 8#022) == 0 )) || return 1
        [[ $path != / ]] || return 0
        path=${path%/*}
        path=${path:-/}
    done
}

# Verdadero si es un archivo regular (tras resolver enlaces) y toda su ruta es de root.
is_root_private_file() {
    local resolved
    resolved=$(realpath -e -- "$1") || return 1
    [[ -f $resolved && ! -L $resolved ]] && is_root_private "$resolved"
}

# Todo lo que se ejecuta o se lee como root/postgres (migrations.sh, SQL, helpers) sale de TRUSTED_DIR.
# En modo manual es el espejo de root (/var/lib/bms/mirror), que se asigna tras elegir la referencia;
# en modo no interactivo es obligatorio y debe ser un directorio de root que nadie mas pueda escribir.
TRUSTED_DIR=${BMS_TRUSTED_DIR:-}
if [[ $NON_INTERACTIVE == true ]]; then
    [[ -n ${BMS_TRUSTED_DIR:-} ]] || die 'BMS_TRUSTED_DIR es obligatorio en modo no interactivo.'
    [[ $TRUSTED_DIR == /* && -d $TRUSTED_DIR ]] || die 'BMS_TRUSTED_DIR debe ser una ruta absoluta existente.'
    [[ $(realpath -- "$TRUSTED_DIR") != "$(realpath -- "$SOURCE_DIR")" ]] ||
        die 'BMS_TRUSTED_DIR no puede ser el directorio de codigo fuente.'
    is_root_private "$TRUSTED_DIR" ||
        die 'BMS_TRUSTED_DIR (y cada directorio que lo contiene) debe ser de root y no escribible por grupo u otros.'
    [[ -f $TRUSTED_DIR/scripts/ubuntu/migrations.sh && -f $TRUSTED_DIR/scripts/ubuntu/core-update.sh ]] ||
        die 'BMS_TRUSTED_DIR no contiene los scripts de BMS.'
    readonly TRUSTED_DIR
fi

# El script que corre como root debe estar en un lugar que solo root pueda modificar.
SCRIPT_PATH=$(realpath -- "$0")
SCRIPT_DIR=${SCRIPT_PATH%/*}
if ! is_root_private_file "$SCRIPT_PATH"; then
    die "update.sh esta en $SCRIPT_DIR, una ruta que no es solo de root (o es un enlace) y podria haber sido alterada. Descarga update.sh y mirror.sh desde https://raw.githubusercontent.com/alexcalbri/BMS/master/scripts/ubuntu/ a un directorio de root (por ejemplo /root/bms-update) y ejecuta sudo bash /root/bms-update/update.sh."
fi
readonly CONFIG_FILE=/etc/bms/server.env
readonly SERVICE_NAME=bms.service
readonly NGINX_SITE=/etc/nginx/sites-available/bms
readonly ACME_ROOT=/var/www/bms-acme
# Todo lo que escribe root vive fuera de lo que bms puede modificar: /opt/bms es de root.
readonly ROOT_STATE_DIR=/var/lib/bms
readonly BACKUP_ROOT=$ROOT_STATE_DIR/backups
readonly NGINX_BACKUP_DIR=$ROOT_STATE_DIR/nginx-backups
readonly BUILD_LOG_DIR=/var/log/bms-update
readonly UPDATE_SWAP_FILE=$ROOT_STATE_DIR/update.swap
readonly LEGACY_SWAP_FILE=$APP_DIR/update.swap
readonly APP_HOME_DIR=$APP_DIR/home
# Usuario que compila (A3 de SECURITY_FIXES.md): no es el del servicio, asi el codigo de la compilacion (plugins y
# dependencias de Gradle, Node) no puede leer el entorno ni los archivos del servidor en marcha.
readonly DEFAULT_BUILD_USER=bms-build
readonly BUILD_HOME_DIR=$APP_DIR/build-home
# Se compila en un arbol nuevo (lo escribe el usuario de compilacion, root no lo lee directamente).
readonly BUILD_TREE=$APP_DIR/build-tree
readonly KEEP_BACKUPS=5
readonly KEEP_DB_DUMPS=3
readonly KEEP_ENV_BACKUPS=3
readonly KEEP_LOGS=10
readonly DEFAULT_PROVISIONER=bms_provisioner
readonly WEB_DIST_PUBLIC_KEY=/usr/local/lib/bms/web_dist_public.pem
# Same limits as install.sh: the production webpack build needs extra memory for Node. The swap itself follows the
# owner's rule (swap = 2 x RAM, the swap-rule block above), not a fixed size.
readonly GRADLE_JVM_ARGS="-Xmx1536M -Dfile.encoding=UTF-8"
readonly NODE_OPTIONS_VALUE="--max-old-space-size=3072"
readonly APP_PORT=8080
UPDATE_SWAP_CREATED=false
PROVISIONER_PASSFILE=''

# Where a failed update is, for the automatic rollback (on_update_exit).
#   prepare  nothing on the server changed yet          stopped  the service is stopped, binaries untouched
#   swapped  the new binaries are in place              done     the new release answers
STAGE=prepare
LAYOUT_CHANGED=false
APP_SWAPPED=false
WEB_SWAPPED=false
DROPIN_BACKUP=''
PREVIOUS_SOURCE_COMMIT=''
BACKUP_DIR=''
BUILD_USER=$DEFAULT_BUILD_USER
BUILD_HOME=$BUILD_HOME_DIR
BUILD_DIR=$BUILD_TREE
CI_WEB_DIR=''
WEB_DIST_ROOT_OWNED=false
PROVISIONER=''
# The server owner roles (validated, one per line) as step 0 read them, before anything changed: the role move and the
# rollback use this list and never read it again.
LAYOUT_OWNER_ROLES=''
# The runtime role's attributes (CREATEDB, CREATEROLE...) as step 0 read them: the move clears them, the rollback gives them back.
LAYOUT_RUNTIME_ATTRIBUTES=''
readonly DEPLOYED_FILE=$ROOT_STATE_DIR/deployed-commit
readonly ALLOWED_SIGNERS=/usr/local/lib/bms/allowed_signers

# BEGIN space (scripts/ubuntu/tests/swap_rule_test.sh and update_freeze_test.sh run these two functions; they need bms_ascii_match and
# bms_backup_space_ok, backup.sh)
# The closest existing directory at or above [path] (the directory may not exist yet).
bms_existing_ancestor() {
    local path=$1
    while [[ ! -e $path && $path == */* ]]; do path=${path%/*}; [[ -n $path ]] || path=/; done
    [[ -e $path ]] || return 1
    printf '%s\n' "$path"
}

# Whether every need fits. The arguments are pairs "directory bytes"; the needs on the same file system add up (the update's backups,
# its temporary swap file, the copies of the distribution and the jars can all be on one disk) and each file system is measured once
# with bms_backup_space_ok, which keeps 2 GiB free. Needs on different file systems are not added to each other (B8).
bms_space_needs_ok() {
    local -A need=() where=()
    local dir bytes id
    while (( $# >= 2 )); do
        dir=$(bms_existing_ancestor "$1") || return 1
        bytes=$2
        shift 2
        bms_ascii_match "$bytes" '^[0-9]{1,18}$' || return 1
        id=$(stat -c %d -- "$dir" 2>/dev/null) && [[ -n $id ]] || return 1
        need[$id]=$(( ${need[$id]:-0} + bytes ))
        where[$id]=$dir
    done
    for id in "${!need[@]}"; do
        bms_backup_space_ok "${where[$id]}" "${need[$id]}" || return 1
    done
    return 0
}
# END space

# BEGIN swap-file (scripts/ubuntu/tests/swap_rule_test.sh runs these three functions with shimmed fallocate/mkswap/swapon)
SWAP_MEMINFO_FILE=/proc/meminfo
SWAP_PROCS_FILE=/proc/swaps
# Whether [file] is an active swap area (the first column of /proc/swaps).
update_swap_active() { awk 'NR > 1 { print $1 }' "$SWAP_PROCS_FILE" 2>/dev/null | grep -Fxq -- "$1"; }

# Called from the EXIT trap, and by --rehearse: whatever step fails is reported and the next one is still done (a swapoff that
# fails must not stop the rest of the cleanup: the file of an active swap cannot be removed, which is reported too).
# shellcheck disable=SC2329 # called from the EXIT trap
cleanup_update_swap() {
    [[ $UPDATE_SWAP_CREATED == true ]] || return 0
    swapoff "$UPDATE_SWAP_FILE" >/dev/null 2>&1 || true
    if update_swap_active "$UPDATE_SWAP_FILE"; then
        printf 'AVISO: no se pudo desactivar el swap temporal %s: desactivalo con swapoff y borralo.\n' "$UPDATE_SWAP_FILE" >&2
    fi
    if rm -f -- "$UPDATE_SWAP_FILE"; then UPDATE_SWAP_CREATED=false
    else printf 'AVISO: no se pudo borrar %s: borralo a mano.\n' "$UPDATE_SWAP_FILE" >&2; fi
    return 0
}

recover_stale_update_swap() {
    [[ -e $UPDATE_SWAP_FILE ]] || return 0
    printf 'Se encontro swap temporal de una actualizacion anterior interrumpida; se recupera.\n'
    if update_swap_active "$UPDATE_SWAP_FILE"; then
        swapoff "$UPDATE_SWAP_FILE" || return 1
    fi
    rm -f -- "$UPDATE_SWAP_FILE"
}

# Owner's rule: swap = 2 x RAM (swap-rule block). What is missing is a temporary swap file at UPDATE_SWAP_FILE, removed
# when the script ends; with no room for it (the missing swap plus 2 GiB of margin) the update stops here, in step 0,
# with nothing changed. EVERY step is checked and a failure is a return status 1 with its message on stderr (the callers
# decide: update.sh ends, the rehearsal reports a FAIL): this function also runs where "set -e" does not apply (the
# rehearsal), and a compilation that goes on without the swap it asked for takes the server down. At the end the file must
# be listed as active in /proc/swaps.
ensure_update_swap() {
    local avail_kb decision action mib
    # Before measuring: a leftover active swap would count as available and then never be removed.
    recover_stale_update_swap || { printf 'ERROR: no se pudo recuperar el swap temporal anterior %s. No se cambio nada.\n' "$UPDATE_SWAP_FILE" >&2; return 1; }
    avail_kb=$(bms_swap_avail_kb "$ROOT_STATE_DIR") || { printf 'ERROR: No se pudo medir el espacio libre de %s para la regla de swap. No se cambio nada.\n' "$ROOT_STATE_DIR" >&2; return 1; }
    decision=$(bms_swap_decision "$SWAP_MEMINFO_FILE" "$avail_kb") || { printf 'ERROR: No se pudo leer MemTotal y SwapTotal de /proc/meminfo para la regla de swap. No se cambio nada.\n' >&2; return 1; }
    read -r action mib <<< "$decision"
    case $action in
        ok)
            printf 'PASS swap: ya hay swap >= 2xRAM\n'
            return 0 ;;
        create) ;;
        *) printf 'ERROR: Faltan %s MiB de swap para la regla 2xRAM y no hay disco libre. No se cambio nada.\n' "$mib" >&2; return 1 ;;
    esac

    printf 'Regla del dueno: swap = 2xRAM; se crea swap temporal de %s MiB\n' "$mib"
    # Set before the file exists: whatever is left of a failed creation or activation is removed on exit.
    UPDATE_SWAP_CREATED=true
    if command -v fallocate >/dev/null 2>&1; then
        fallocate -l "${mib}M" "$UPDATE_SWAP_FILE" ||
            dd if=/dev/zero of="$UPDATE_SWAP_FILE" bs=1M count="$mib" status=none ||
            { printf 'ERROR: No se pudo crear el archivo de swap %s (%s MiB). El ensayo y la actualizacion no siguen sin el swap.\n' "$UPDATE_SWAP_FILE" "$mib" >&2; return 1; }
    else
        dd if=/dev/zero of="$UPDATE_SWAP_FILE" bs=1M count="$mib" status=none ||
            { printf 'ERROR: No se pudo crear el archivo de swap %s (%s MiB). El ensayo y la actualizacion no siguen sin el swap.\n' "$UPDATE_SWAP_FILE" "$mib" >&2; return 1; }
    fi
    chmod 600 -- "$UPDATE_SWAP_FILE" || { printf 'ERROR: No se pudo proteger %s (chmod 600).\n' "$UPDATE_SWAP_FILE" >&2; return 1; }
    mkswap "$UPDATE_SWAP_FILE" >/dev/null || { printf 'ERROR: mkswap fallo sobre %s.\n' "$UPDATE_SWAP_FILE" >&2; return 1; }
    swapon "$UPDATE_SWAP_FILE" || { printf 'ERROR: swapon fallo sobre %s.\n' "$UPDATE_SWAP_FILE" >&2; return 1; }
    update_swap_active "$UPDATE_SWAP_FILE" || { printf 'ERROR: %s no figura como swap activo en %s despues de swapon.\n' "$UPDATE_SWAP_FILE" "$SWAP_PROCS_FILE" >&2; return 1; }
    return 0
}
# END swap-file

# The JDK the build and the package rebuild tool run with (JAVA_HOME of the caller, else the Ubuntu OpenJDK 21).
UPDATE_JAVA_HOME=''
resolve_update_java_home() {
    if [[ -n ${JAVA_HOME:-} && -x $JAVA_HOME/bin/java ]]; then
        UPDATE_JAVA_HOME=$JAVA_HOME
    else
        UPDATE_JAVA_HOME="/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)"
    fi
}

# The build runs as the build user with a clean environment (nothing of root's), no user-level Gradle, Maven or npm
# settings and no local build cache: a build can only use what the tree and the dependency caches give it.
run_gradle() {
    clean_build_home_config
    # HOME explicito: /opt/bms es de root; el usuario de compilacion tiene su propio directorio.
    runuser -u "$BUILD_USER" -- env -i \
        PATH=/usr/local/bin:/usr/bin:/bin \
        LANG=C.UTF-8 \
        HOME="$BUILD_HOME" \
        GRADLE_USER_HOME="$BUILD_HOME/.gradle" \
        JAVA_HOME="$UPDATE_JAVA_HOME" \
        NODE_OPTIONS="$NODE_OPTIONS_VALUE" \
        bash ./gradlew \
        --no-daemon \
        --no-configuration-cache \
        --no-build-cache \
        --max-workers=1 \
        --console=plain \
        "-Dorg.gradle.jvmargs=$GRADLE_JVM_ARGS" \
        "-Dorg.gradle.caching=false" \
        "-Pkotlin.compiler.execution.strategy=in-process" \
        "$@"
}

# Settings a build could have left in the build user's home for the next one (init scripts, gradle.properties,
# repository mirrors, the local build cache) are removed before each build, as that user (no link is followed by root).
clean_build_home_config() {
    runuser -u "$BUILD_USER" -- rm -rf --one-file-system -- \
        "$BUILD_HOME/.gradle/gradle.properties" "$BUILD_HOME/.gradle/init.d" "$BUILD_HOME/.gradle/init.gradle" \
        "$BUILD_HOME/.gradle/init.gradle.kts" "$BUILD_HOME/.gradle/caches/build-cache-1" "$BUILD_HOME/.m2/settings.xml" \
        "$BUILD_HOME/.npmrc" "$BUILD_HOME/.yarnrc" "$BUILD_HOME/.yarnrc.yml" "$BUILD_HOME/.gitconfig" "$BUILD_HOME/.config" \
        "$BUILD_HOME/.bashrc" "$BUILD_HOME/.profile" 2>/dev/null || true
}

# No process of the build user may outlive a build step (a daemon or a forked helper could change the output after
# root checked it): every one is killed before root reads anything the build produced. With BMS_BUILD_USER=bms the
# build user is the service user, whose processes cannot be killed: then only the Gradle daemons are stopped.
stop_build_user_processes() {
    if [[ $BUILD_USER == bms ]]; then
        runuser -u bms -- env -i PATH=/usr/bin:/bin HOME="$BUILD_HOME" GRADLE_USER_HOME="$BUILD_HOME/.gradle" \
            JAVA_HOME="$UPDATE_JAVA_HOME" bash "$BUILD_DIR/gradlew" -p "$BUILD_DIR" --stop >/dev/null 2>&1 || true
        return 0
    fi
    pkill -KILL -u "$BUILD_USER" 2>/dev/null || true
    for _ in {1..100}; do
        pgrep -u "$BUILD_USER" >/dev/null 2>&1 || return 0
        sleep 0.1
    done
    die "Siguen corriendo procesos de $BUILD_USER despues de la compilacion; no se usa lo compilado."
}

config_has_key() {
    local key=$1
    grep -Eq "^${key}=" "$CONFIG_FILE"
}

config_value() {
    local key=$1
    awk -F= -v key="$key" '$1 == key { sub(/^[^=]*=/, ""); print; exit }' "$CONFIG_FILE"
}

# Sets [key] to [value], replacing the line when the key exists (the copy of server.env in the backup is restored on a
# rollback).
set_config_value() {
    local key=$1 value=$2
    if ! config_has_key "$key"; then
        append_config_value "$key" "$value"
        return
    fi
    [[ $(config_value "$key") == "$value" ]] && return
    awk -v key="$key" -v value="$value" -F= '$1 == key { print key "=" value; next } { print }' "$CONFIG_FILE" > "$CONFIG_FILE.tmp"
    chmod 600 "$CONFIG_FILE.tmp"
    mv -f -- "$CONFIG_FILE.tmp" "$CONFIG_FILE"
    printf 'Configuracion cambiada en server.env: %s\n' "$key"
}

append_config_value() {
    local key=$1
    local value=$2
    if config_has_key "$key"; then
        return
    fi
    printf '%s=%s\n' "$key" "$value" >> "$CONFIG_FILE"
    printf 'Configuracion agregada en server.env: %s\n' "$key"
}

# Conserva solo los N mas recientes (por fecha de modificacion) de un patron dentro de un directorio.
prune_old() {
    local dir=$1 pattern=$2 keep=$3 item
    while IFS= read -r item; do
        rm -rf --one-file-system -- "$item"
    done < <(find "$dir" -mindepth 1 -maxdepth 1 -name "$pattern" -printf '%T@ %p\n' | sort -rn | tail -n "+$((keep + 1))" | cut -d' ' -f2-)
}

# jdbc:postgresql://host:port/database -> jdbc:postgresql://host:port/ (TENANT_JDBC_URL_PREFIX).
tenant_prefix_of() {
    [[ -n $1 && ${1%/*}/ != "$1/" ]] || return 1
    printf '%s/\n' "${1%/*}"
}

# BEGIN packages (pure functions plus the file checks on the rebuild result: scripts/ubuntu/tests/update_packages_test.sh runs
# them on files; they need jq, bms_ascii_match and the validators block; none of them touches PostgreSQL, the service or
# /opt/bms)
# The recompilation of every installed package (CRM_EXTENSION_API.md C0.8 and C0.9). What the control database says about
# a package is DATA: it goes through validators and through jq (--arg), never into a command line, a regex or SQL text.
# The SQL these functions print has fixed text; every value reaches psql as a -v variable and is quoted there (:'name').
# Sentinel for a NULL in the values and files below: no validated value (an identifier, a version, a URL, a hash, a path, base64) can
# contain braces, and jq's @tsv leaves them alone.
BMS_NULL='{null}'
# The repository the release mode recompiles from (the one mirror.sh mirrors): a package pinned to another repository is
# not part of a release and cannot be recompiled from one.
BMS_PACKAGE_OFFICIAL_REPO=alexcalbri/BMS

# Problems found by a check are printed on stderr, one line each, and counted here (the caller sets BMS_PACKAGE_FAILED=0 first).
BMS_PACKAGE_FAILED=0
bms_package_problem() { printf '%s\n' "$*" >&2; BMS_PACKAGE_FAILED=1; }

# Control characters out of a stream (a terminal escape sequence in a build log must not reach root's terminal): the C0
# controls and DEL, and the C1 controls in their UTF-8 form (\xc2\x80-\xc2\x9f, among them CSI = \xc2\x9b, which a terminal
# obeys like ESC [ and which [:cntrl:] does not catch in every locale). bms_clean_log keeps tabs and newlines (a log),
# bms_clean_line drops them too (one line of a report). Both work on bytes (LC_ALL=C), whatever the caller's locale.
bms_clean_log() { LC_ALL=C tr -d '\000-\010\013-\037\177' | LC_ALL=C sed 's/\xc2[\x80-\x9f]//g'; }
bms_clean_line() { LC_ALL=C tr -d '\000-\037\177' | LC_ALL=C sed 's/\xc2[\x80-\x9f]//g'; }

# The first line of [text], without control characters, at most 300 characters.
bms_package_text() {
    printf '%s\n' "${1%%$'\n'*}" | bms_clean_line | LC_ALL=C.UTF-8 cut -c1-300
}

# Name of the jar a build leaves (ModulePackageBuilder: <id>-<version>.jar; ExtensionPackageBuilder: <id>-<version>-<12 hex of
# the tree hash>.jar), for [kind] module or extension.
bms_package_jar_name_ok() {
    local kind=$1 id=$2 version=$3 name=$4
    valid_package_id "$id" && valid_package_version "$version" || return 1
    case $kind in
        module) [[ $name == "$id-$version.jar" ]] ;;
        extension) bms_ascii_match "$name" "^${id}-${version//./\\.}-[0-9a-f]{12}\\.jar\$" ;;
        *) return 1 ;;
    esac
}

# Where a validated package lives (the folder and the path the server stores in installed_package_path).
bms_package_installed_path_ok() {
    local root=$1 kind=$2 id=$3 path=$4 folder
    case $kind in
        module) folder=server-modules ;;
        extension) folder=server-extensions ;;
        *) return 1 ;;
    esac
    valid_package_id "$id" || return 1
    [[ $root == /* && $root != *[[:space:]]* ]] || return 1
    [[ $path == "$root/$folder/$id/"* && $path != *..* ]] || return 1
    bms_ascii_match "${path#"$root/$folder/$id/"}" '^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\.jar$'
}

# [url] with its 40-hex commit replaced by [commit], for a package of the official repository only. Module: codeload zip;
# extension: github tree. Fails for any other host, repository or shape.
bms_package_release_url() {
    local kind=$1 url=$2 commit=$3
    bms_ascii_match "$commit" '^[0-9a-f]{40}$' || return 1
    case $kind in
        module)
            bms_ascii_match "$url" "^(https://codeload\\.github\\.com/$BMS_PACKAGE_OFFICIAL_REPO/zip/)[0-9a-f]{40}\$" || return 1
            printf '%s%s\n' "${BASH_REMATCH[1]}" "$commit" ;;
        extension)
            bms_ascii_match "$url" "^(https://github\\.com/$BMS_PACKAGE_OFFICIAL_REPO/tree/)[0-9a-f]{40}(/.+)\$" || return 1
            printf '%s%s%s\n' "${BASH_REMATCH[1]}" "$commit" "${BASH_REMATCH[2]}" ;;
        *) return 1 ;;
    esac
}

# The path of the module catalog inside the repository, from MODULE_CATALOG_URL (https://github.com/<o>/<r>/tree/<ref>/<path>);
# "modules" when it has another shape or a path the CLI would refuse (a segment "." or "..", an empty one).
bms_package_catalog_path() {
    local url=${1:-} path
    if bms_ascii_match "$url" '^https://github\.com/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/[A-Za-z0-9][A-Za-z0-9._-]{0,99}/tree/[A-Za-z0-9_.-]+/([A-Za-z0-9._/-]{1,100})$'; then
        path=${BASH_REMATCH[1]%/}
        if bms_package_path_ok "$path"; then
            printf '%s\n' "$path"
            return 0
        fi
    fi
    printf 'modules\n'
}

# plan.json (CRM_EXTENSION_API.md C0.8) from what the control database holds, as JSON lines (one object per row):
#   [modules.jsonl]     {"id","version","url","sha","path"}                       installed module packages
#   [extensions.jsonl]  {"id","module","version","min","type","url","sha","path"} installed external extensions
#   [hashes.jsonl]      {"sha","module"}                                          authorized unsigned packages
# Prints plan.json on stdout. Every value is validated; whatever is wrong is listed on stderr (one line each) and the
# status is 1, so nothing is built and nothing changes. An extension installed from a ZIP or a URL cannot be rebuilt (the
# server does not keep the ZIP): it is listed by name. [mode]: installed (the same version) or release (the version of the
# release tree, only for packages of the official repository).
# Arguments: modules.jsonl extensions.jsonl hashes.jsonl core-version signature-enforced(true|false) catalog-path packages-root mode
bms_package_plan_build() {
    local modules_file=$1 extensions_file=$2 hashes_file=$3 core=$4 enforced=$5 catalog=$6 root=$7 mode=$8
    local modules='[]' extensions='[]' hash_modules='[]' hash_extensions='[]'
    local line fields id module version min type url sha path is_module zip_ids=() bad
    valid_package_version "$core" || { printf 'La version del Core del commit no es valida: %q.\n' "$core" >&2; return 1; }
    [[ $enforced == true || $enforced == false ]] || { printf 'signatureEnforced debe ser true o false.\n' >&2; return 1; }
    [[ $mode == installed || $mode == release ]] || { printf 'Modo de paquetes desconocido: %q.\n' "$mode" >&2; return 1; }
    bms_package_path_ok "$catalog" || { printf 'La ruta del catalogo de modulos no es valida (sin segmentos "." ni ".."): %q.\n' "$catalog" >&2; return 1; }
    BMS_PACKAGE_FAILED=0

    while IFS= read -r line || [[ -n $line ]]; do
        [[ -n $line ]] || continue
        fields=$(jq -r '[.id, .version, .url, .sha, .path] | map(if . == null or . == "" then "{null}" else tostring end) | @tsv' <<< "$line" 2>/dev/null) || { bms_package_problem 'Una fila de server_modules no se pudo leer.'; continue; }
        IFS=$'\t' read -r id version url sha path <<< "$fields"
        bad=''
        valid_package_id "$id" || bad+=' id'
        valid_package_version "$version" || bad+=' version'
        valid_module_package_url "$url" || bad+=' package_url'
        [[ $sha == "$BMS_NULL" ]] || valid_sha256 "$sha" || bad+=' package_sha256'
        bms_package_installed_path_ok "$root" module "$id" "$path" || bad+=' installed_package_path'
        if [[ -z $bad && $mode == release ]]; then bms_package_release_url module "$url" 0000000000000000000000000000000000000000 >/dev/null || bad+=' package_url (no es del repositorio oficial)'; fi
        if [[ -n $bad ]]; then
            if valid_package_id "$id"; then bms_package_problem "El modulo $id tiene valores no validos en server_modules:$bad."; else bms_package_problem "Hay un modulo con un id no valido en server_modules."; fi
            continue
        fi
        modules=$(jq -c --arg id "$id" --arg version "$version" --arg url "$url" --arg catalog "$catalog" \
            '. + [{id: $id, version: $version, packageUrl: $url, catalogPath: $catalog}]' <<< "$modules") || return 1
    done < "$modules_file"

    while IFS= read -r line || [[ -n $line ]]; do
        [[ -n $line ]] || continue
        fields=$(jq -r '[.id, .module, .version, .min, .type, .url, .sha, .path] | map(if . == null or . == "" then "{null}" else tostring end) | @tsv' <<< "$line" 2>/dev/null) || { bms_package_problem 'Una fila de server_extensions no se pudo leer.'; continue; }
        IFS=$'\t' read -r id module version min type url sha path <<< "$fields"
        if ! valid_package_id "$id"; then bms_package_problem 'Hay una extension con un id no valido en server_extensions.'; continue; fi
        case $type in
            github) ;;
            zip|url) zip_ids+=("$id"); continue ;;
            *) bms_package_problem "La extension $id tiene un origen que no se puede recompilar (source_type no valido)."; continue ;;
        esac
        bad=''
        valid_package_id "$module" || bad+=' module_id'
        valid_package_version "$version" || bad+=' version'
        [[ $min == "$BMS_NULL" ]] || valid_package_version "$min" || bad+=' min_module_version'
        if ! valid_extension_source_url "$url"; then
            bad+=' source_url (debe ser https://github.com/<dueno>/<repo>/tree/<commit de 40 hex>/<carpeta>/<id>, sin segmentos "." ni "..", como exige PackageRebuildCli)'
        elif ! extension_source_url_ends_in_id "$url" "$id"; then
            bad+=" source_url (la ultima parte debe ser el id de la extension, $id; PackageRebuildCli la rechazaria)"
        fi
        [[ $sha == "$BMS_NULL" ]] || valid_sha256 "$sha" || bad+=' package_sha256'
        bms_package_installed_path_ok "$root" extension "$id" "$path" || bad+=' installed_package_path'
        if [[ -z $bad && $mode == release ]]; then bms_package_release_url extension "$url" 0000000000000000000000000000000000000000 >/dev/null || bad+=' source_url (no es del repositorio oficial)'; fi
        if [[ -n $bad ]]; then bms_package_problem "La extension $id tiene valores no validos en server_extensions:$bad."; continue; fi
        extensions=$(jq -c --arg id "$id" --arg module "$module" --arg version "$version" --arg url "$url" \
            '. + [{id: $id, module: $module, version: $version, sourceType: "github", sourceUrl: $url}]' <<< "$extensions") || return 1
    done < "$extensions_file"

    for id in ${zip_ids[@]+"${zip_ids[@]}"}; do
        bms_package_problem "La extension $id se instalo desde ZIP/URL y no se puede recompilar: vuelve a subirla despues o quitala."
    done

    while IFS= read -r line || [[ -n $line ]]; do
        [[ -n $line ]] || continue
        fields=$(jq -r '[.sha, .module] | map(if . == null then "{null}" else tostring end) | @tsv' <<< "$line" 2>/dev/null) || { bms_package_problem 'Una autorizacion sin firma no se pudo leer.'; continue; }
        IFS=$'\t' read -r sha is_module <<< "$fields"
        if ! valid_sha256 "$sha" || [[ $is_module != true && $is_module != false ]]; then bms_package_problem 'Una autorizacion sin firma tiene un hash no valido en extension_unsigned_authorizations.'; continue; fi
        if [[ $is_module == true ]]; then
            hash_modules=$(jq -c --arg sha "$sha" '. + [$sha]' <<< "$hash_modules") || return 1
        else
            hash_extensions=$(jq -c --arg sha "$sha" '. + [$sha]' <<< "$hash_extensions") || return 1
        fi
    done < "$hashes_file"

    (( BMS_PACKAGE_FAILED == 0 )) || return 1
    jq -n --arg core "$core" --argjson enforced "$enforced" --argjson modules "$modules" --argjson extensions "$extensions" \
        --argjson hm "$hash_modules" --argjson he "$hash_extensions" \
        '{core: $core, signatureEnforced: $enforced, authorizedHashes: {modules: ($hm | unique), extensions: ($he | unique)}, modules: $modules, extensions: $extensions}'
}

# What a rebuild must have produced: "kind<TAB>id<TAB>version" per package of plan.json, sorted.
bms_package_plan_items() {
    jq -r '(.modules[] | ["module", .id, .version]), (.extensions[] | ["extension", .id, .version]) | @tsv' "$1" | LC_ALL=C sort
}

# result.json of PackageRebuildCli (C0.8) checked as root, after every process of the build user is gone. [result] is
# <stage>/result.json, a list of entries (or {"packages": [...]}), one per package of [plan]:
#   {"kind","id","oldVersion","newVersion","ok","jar","sha256","signed","keyId","manifest","error"} (+ "packageSha256", the tree
#   hash of an extension, for release mode; see the report of this step)
# Everything is validated here; nothing of it is trusted: a jar must be a regular file with one link, below the stage
# directory without any link on its path, named as the builders name it, with the sha256 the entry says. Each good jar is
# copied into the root-owned [out]/jars/, and [out]/validated.json is written for the install step. Every problem is
# printed on stderr; status 1 if there is any (a FAIL entry included). Arguments: result.json plan.json mode stage out
bms_package_results_check() {
    local result=$1 plan=$2 mode=$3 stage=$4 out=$5
    local stage_real copy entries entry fields kind id old new ok jar sha signed key tree error manifest path resolved copy_jar actual
    local expected found validated='[]' count
    BMS_PACKAGE_FAILED=0
    stage_real=$(realpath -e -- "$stage" 2>/dev/null) || { bms_package_problem 'No existe el directorio de paquetes compilados.'; return 1; }
    [[ $stage_real == "$stage" && -d $stage_real && ! -L $stage ]] || { bms_package_problem 'El directorio de paquetes compilados es un enlace o no esta normalizado.'; return 1; }
    [[ -f $result && ! -L $result ]] || { bms_package_problem 'PackageRebuildCli no dejo result.json (o es un enlace).'; return 1; }
    [[ $(stat -c %s -- "$result") -le 4194304 ]] || { bms_package_problem 'result.json es demasiado grande.'; return 1; }
    install -d -m 700 -- "$out/jars" || return 1
    copy=$out/result.json
    bms_safe_copy "$result" "$copy" 4194304 || { bms_package_problem 'No se pudo copiar result.json.'; return 1; }
    entries=$(jq -c 'if type == "array" then . elif (type == "object" and (.packages | type) == "array") then .packages else error("formato") end | .[]' "$copy" 2>/dev/null) ||
        { bms_package_problem 'result.json no tiene el formato esperado (una lista con una entrada por paquete).'; return 1; }
    expected=$(bms_package_plan_items "$plan") || return 1
    found=''

    while IFS= read -r entry; do
        [[ -n $entry ]] || continue
        fields=$(jq -r '[(.kind // ""), (.id // ""), (.oldVersion // ""), (.newVersion // ""), (if .ok == true then "true" else "false" end), (.jar // ""), (.sha256 // ""),
            (if .signed == true then "true" elif .signed == false then "false" else "" end), (.keyId // ""), (.packageSha256 // "")]
            | map(if . == "" then "{null}" else tostring end) | @tsv' <<< "$entry" 2>/dev/null) || { bms_package_problem 'Una entrada de result.json no se pudo leer.'; continue; }
        IFS=$'\t' read -r kind id old new ok jar sha signed key tree <<< "$fields"
        case $kind in module|modules) kind=module ;; extension|extensions) kind=extension ;; *) bms_package_problem "Una entrada de result.json tiene un kind desconocido."; continue ;; esac
        if ! valid_package_id "$id"; then bms_package_problem "Una entrada $kind de result.json tiene un id no valido."; continue; fi
        if ! valid_package_version "$old" || { [[ $new != "$BMS_NULL" ]] && ! valid_package_version "$new"; }; then
            bms_package_problem "La entrada $kind/$id de result.json tiene una version no valida."
            continue
        fi
        if ! grep -Fxq -- "$(printf '%s\t%s\t%s' "$kind" "$id" "$old")" <<< "$expected"; then
            bms_package_problem "result.json trae $kind/$id $old, que no esta en el plan."
            continue
        fi
        found+=$(printf '%s\t%s\t%s\n' "$kind" "$id" "$old")$'\n'
        if [[ $ok != true ]]; then
            error=$(jq -r '.error // ""' <<< "$entry" 2>/dev/null) || error=''
            bms_package_problem "FAIL paquete $kind/$id: $(bms_package_text "$error")"
            continue
        fi
        if [[ $new == "$BMS_NULL" ]]; then bms_package_problem "La entrada $kind/$id no trae newVersion."; continue; fi
        if [[ $mode == installed ]]; then
            [[ $new == "$old" ]] || { bms_package_problem "$kind/$id: el modo installed debe compilar la misma version ($old), pero salio $new."; continue; }
        elif [[ $(printf '%s\n%s\n' "$old" "$new" | LC_ALL=C sort -V | head -n 1) != "$old" ]]; then
            bms_package_problem "$kind/$id: la version del arbol ($new) es menor que la instalada ($old)."
            continue
        fi
        # The jar: relative paths are relative to the stage directory.
        [[ $jar != "$BMS_NULL" ]] || { bms_package_problem "La entrada $kind/$id no trae jar."; continue; }
        path=$jar
        [[ $path == /* ]] || path=$stage_real/$path
        resolved=$(realpath -e -- "$path" 2>/dev/null) || { bms_package_problem "$kind/$id: el jar no existe."; continue; }
        if [[ $resolved != "$path" || $resolved != "$stage_real"/* || ! -f $resolved || -L $resolved ]]; then
            bms_package_problem "$kind/$id: el jar no es un archivo normal dentro de $stage_real (enlaces o rutas no permitidas)."
            continue
        fi
        bms_package_jar_name_ok "$kind" "$id" "$new" "${resolved##*/}" || { bms_package_problem "$kind/$id: el nombre del jar no es el que dejan los constructores."; continue; }
        [[ $(stat -c %h -- "$resolved") == 1 && $(stat -c %s -- "$resolved") -le 268435456 ]] || { bms_package_problem "$kind/$id: el jar tiene varios enlaces duros o pesa demasiado."; continue; }
        valid_sha256 "$sha" || { bms_package_problem "$kind/$id: sha256 no valido en result.json."; continue; }
        copy_jar=$out/jars/$kind-$id.jar
        bms_safe_copy "$resolved" "$copy_jar" 268435456 || { bms_package_problem "$kind/$id: no se pudo copiar el jar."; continue; }
        chmod 600 -- "$copy_jar"
        actual=$(sha256sum -- "$copy_jar" | awk '{ print $1 }')
        [[ $actual == "$sha" ]] || { bms_package_problem "$kind/$id: el sha256 del jar no coincide con el de result.json."; continue; }
        [[ $(head -c 2 -- "$copy_jar") == PK ]] || { bms_package_problem "$kind/$id: el jar no es un archivo zip."; continue; }
        # Signature data, tree hash and manifest: only what the registration needs.
        if [[ $signed != "$BMS_NULL" && $signed != true && $signed != false ]]; then bms_package_problem "$kind/$id: signed no valido."; continue; fi
        if [[ $key != "$BMS_NULL" ]] && ! bms_ascii_match "$key" '^[A-Za-z0-9._:@/+=-]{1,128}$'; then bms_package_problem "$kind/$id: keyId no valido."; continue; fi
        if [[ $tree != "$BMS_NULL" ]] && ! valid_sha256 "$tree"; then bms_package_problem "$kind/$id: packageSha256 no valido."; continue; fi
        manifest=null
        if [[ $kind == extension && $mode == release ]]; then
            [[ $signed != "$BMS_NULL" ]] || { bms_package_problem "$kind/$id: en modo release result.json debe decir si esta firmada."; continue; }
            [[ $tree != "$BMS_NULL" ]] || { bms_package_problem "$kind/$id: en modo release result.json debe traer packageSha256 (el hash del arbol)."; continue; }
            manifest=$(jq -c '.manifest' <<< "$entry" 2>/dev/null) || manifest=''
            if [[ -z $manifest || ${#manifest} -gt 65536 ]] || ! jq -e --arg id "$id" --arg new "$new" '
                type == "object" and .id == $id and .version == $new and ((.module | type) == "string") and (.module | test("^[a-z][a-z0-9_]{0,62}$"))
                and (((.minModuleVersion // null) == null) or (((.minModuleVersion | type) == "string") and (.minModuleVersion | test("^[0-9]+\\.[0-9]+\\.[0-9]+$"))))' <<< "$manifest" >/dev/null 2>&1; then
                bms_package_problem "$kind/$id: el manifiesto de result.json no es un extension.json valido de la version $new."
                continue
            fi
        fi
        validated=$(jq -c --arg kind "$kind" --arg id "$id" --arg old "$old" --arg new "$new" --arg jarName "${resolved##*/}" --arg sha "$sha" \
            --arg signed "$signed" --arg key "$key" --arg tree "$tree" --argjson manifest "$manifest" \
            '. + [{kind: $kind, id: $id, old: $old, new: $new, jarName: $jarName, sha256: $sha,
                   signed: (if $signed == "true" then true elif $signed == "false" then false else null end),
                   keyId: (if $key == "{null}" then null else $key end), treeSha: (if $tree == "{null}" then null else $tree end), manifest: $manifest}]' <<< "$validated") || return 1
    done <<< "$entries"

    # Exactly the packages of the plan, no more and no fewer.
    count=$(grep -c . <<< "$found" || true)
    if [[ $(LC_ALL=C sort <<< "${found%$'\n'}") != "$expected" ]]; then
        bms_package_problem "result.json no tiene exactamente una entrada por cada paquete del plan ($count de $(grep -c . <<< "$expected" || true))."
    fi
    (( BMS_PACKAGE_FAILED == 0 )) || return 1
    ( umask 077; printf '%s\n' "$validated" > "$out/validated.json" ) || return 1
}

# JSON lines of the CURRENT rows for rows.tsv and the rollback (what the plan names, nothing else), as TSV:
#   module     id version package_url package_sha256 installed_package_path
#   extension  id version min_module_version source_url package_sha256 signed key_id(base64) installed_package_path manifest(base64) updated_at
#              (updated_at as UTC ISO 8601 with microseconds and Z, written by the query itself: it does not depend on DateStyle)
# NULL is {null}; no field is ever empty. Every value goes through the validators again. Arguments: modules-full.jsonl
# extensions-full.jsonl plan.json packages-root. Prints the lines on stdout; status 1 on any value that does not validate.
bms_package_rows_tsv() {
    local modules_file=$1 extensions_file=$2 plan=$3 root=$4 line fields id version url sha path min signed key manifest updated bad failed=0 wanted
    wanted=$(bms_package_plan_items "$plan") || return 1
    while IFS= read -r line || [[ -n $line ]]; do
        [[ -n $line ]] || continue
        fields=$(jq -r '[.id, .version, .url, .sha, .path] | map(if . == null or . == "" then "{null}" else tostring end) | @tsv' <<< "$line" 2>/dev/null) || { failed=1; continue; }
        IFS=$'\t' read -r id version url sha path <<< "$fields"
        valid_package_id "$id" || continue
        grep -q -- "^module"$'\t'"$id"$'\t' <<< "$wanted" || continue
        bad=''
        valid_package_version "$version" || bad=1
        valid_module_package_url "$url" || bad=1
        [[ $sha == "$BMS_NULL" ]] || valid_sha256 "$sha" || bad=1
        bms_package_installed_path_ok "$root" module "$id" "$path" || bad=1
        if [[ -n $bad ]]; then printf 'El modulo %s tiene valores que no se pueden guardar para la vuelta atras (no son los del plan).\n' "$id" >&2; failed=1; continue; fi
        printf 'module\t%s\t%s\t%s\t%s\t%s\n' "$id" "$version" "$url" "$sha" "$path"
    done < "$modules_file"
    while IFS= read -r line || [[ -n $line ]]; do
        [[ -n $line ]] || continue
        fields=$(jq -r '[.id, .version, .min, .url, .sha, (if .signed == null then "" else (.signed | tostring) end), (.key // "" | @base64), .path, ((.manifest // {}) | tojson | @base64), .updated]
            | map(if . == null or . == "" then "{null}" else tostring end) | @tsv' <<< "$line" 2>/dev/null) || { failed=1; continue; }
        IFS=$'\t' read -r id version min url sha signed key path manifest updated <<< "$fields"
        valid_package_id "$id" || continue
        grep -q -- "^extension"$'\t'"$id"$'\t' <<< "$wanted" || continue
        bad=''
        valid_package_version "$version" || bad=1
        [[ $min == "$BMS_NULL" ]] || valid_package_version "$min" || bad=1
        valid_extension_source_url "$url" || bad=1
        [[ $sha == "$BMS_NULL" ]] || valid_sha256 "$sha" || bad=1
        [[ $signed == true || $signed == false ]] || bad=1
        bms_ascii_match "$manifest" '^[A-Za-z0-9+/=]+$' || bad=1
        # restore-rows.sh gives psql every value as ONE argument, and Linux refuses an argument over 128 KiB (E2BIG, which only shows
        # inside a rollback): a manifest over 64 KiB (87384 characters in base64) is refused now, in step 0.
        if (( ${#manifest} > 87384 )); then
            printf 'La extension %s tiene un manifiesto de mas de 64 KiB: restore-rows.sh no podria pasarlo a psql en la vuelta atras (limite de argumentos de Linux).\n' "$id" >&2
            failed=1; continue
        fi
        bms_ascii_match "$updated" '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{6}Z$' || bad=1
        bms_package_installed_path_ok "$root" extension "$id" "$path" || bad=1
        if [[ -n $bad ]]; then printf 'La extension %s tiene valores que no se pueden guardar para la vuelta atras (no son los del plan).\n' "$id" >&2; failed=1; continue; fi
        printf 'extension\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$id" "$version" "$min" "$url" "$sha" "$signed" "$key" "$path" "$manifest" "$updated"
    done < "$extensions_file"
    (( failed == 0 ))
}

# The registration of the rebuilt packages as ONE psql script (fixed text; the values are the -v variables that
# bms_package_register_args prints). Every UPDATE must touch exactly one row or the whole transaction fails (psql stops at the
# first error, the connection ends and PostgreSQL rolls everything back). [mode] installed or release; [validated] is
# validated.json; the script counts the packages from it.
bms_package_register_sql() {
    local mode=$1 validated=$2 count i kind
    count=$(jq 'length' "$validated") || return 1
    printf 'BEGIN;\nSET LOCAL search_path = pg_catalog, pg_temp;\n'
    for ((i = 0; i < count; i++)); do
        kind=$(jq -r ".[$i].kind" "$validated") || return 1
        case $kind in
            module)
                printf "WITH u AS (UPDATE public.server_modules SET version = :'p%s_new', package_url = :'p%s_url', package_sha256 = :'p%s_sha', installed_package_path = :'p%s_path'\n" "$i" "$i" "$i" "$i"
                printf "  WHERE module_id = :'p%s_id' AND version = :'p%s_old' AND NOT locked RETURNING 1)\n" "$i" "$i" ;;
            extension)
                if [[ $mode == release ]]; then
                    printf "WITH u AS (UPDATE public.server_extensions SET version = :'p%s_new', min_module_version = NULLIF(:'p%s_min', ''), source_url = :'p%s_url', package_sha256 = :'p%s_tree',\n" "$i" "$i" "$i" "$i"
                    printf "  signed = (:'p%s_signed')::boolean, key_id = NULLIF(:'p%s_key', ''), installed_package_path = :'p%s_path', manifest = (:'p%s_manifest')::jsonb, updated_at = CURRENT_TIMESTAMP\n" "$i" "$i" "$i" "$i"
                else
                    printf "WITH u AS (UPDATE public.server_extensions SET installed_package_path = :'p%s_path', manifest = jsonb_set(manifest, '{jarSha256}', to_jsonb(:'p%s_sha'::text)), updated_at = CURRENT_TIMESTAMP\n" "$i" "$i"
                fi
                printf "  WHERE id = :'p%s_id' AND version = :'p%s_old' AND status IN ('installed', 'pending_restart') RETURNING 1)\n" "$i" "$i" ;;
            *) return 1 ;;
        esac
        printf '%s\n' 'SELECT count(*) = 1 AS ok FROM u \gset' '\if :ok' '\else'
        printf "DO \$do\$ BEGIN RAISE EXCEPTION 'el registro del paquete %s no afecto exactamente una fila'; END \$do\$;\n" "$i"
        printf '%s\n' '\endif'
    done
    printf 'COMMIT;\n'
}

# The -v variables of that script, one "name=value" per NUL-terminated item. [packages-root] is the folder with
# server-modules/ and server-extensions/; [plan] gives the URL that stays when the mode is installed; [commit] the release.
bms_package_register_args() {
    local mode=$1 validated=$2 plan=$3 root=$4 commit=$5 count i kind id old new sha path url tree signed key manifest min folder
    count=$(jq 'length' "$validated") || return 1
    for ((i = 0; i < count; i++)); do
        kind=$(jq -r ".[$i].kind" "$validated") || return 1
        id=$(jq -r ".[$i].id" "$validated") || return 1
        old=$(jq -r ".[$i].old" "$validated") || return 1
        new=$(jq -r ".[$i].new" "$validated") || return 1
        sha=$(jq -r ".[$i].sha256" "$validated") || return 1
        folder=server-modules
        [[ $kind == module ]] || folder=server-extensions
        path=$root/$folder/$id/$(jq -r ".[$i].jarName" "$validated") || return 1
        if [[ $kind == module ]]; then
            url=$(jq -r --arg id "$id" '.modules[] | select(.id == $id) | .packageUrl' "$plan") || return 1
        else
            url=$(jq -r --arg id "$id" '.extensions[] | select(.id == $id) | .sourceUrl' "$plan") || return 1
        fi
        if [[ $mode == release ]]; then url=$(bms_package_release_url "$kind" "$url" "$commit") || return 1; fi
        printf 'p%s_id=%s\0p%s_old=%s\0p%s_new=%s\0p%s_sha=%s\0p%s_path=%s\0p%s_url=%s\0' "$i" "$id" "$i" "$old" "$i" "$new" "$i" "$sha" "$i" "$path" "$i" "$url"
        if [[ $kind == extension && $mode == release ]]; then
            tree=$(jq -r ".[$i].treeSha" "$validated") || return 1
            signed=$(jq -r ".[$i].signed" "$validated") || return 1
            key=$(jq -r ".[$i].keyId // \"\"" "$validated") || return 1
            min=$(jq -r ".[$i].manifest.minModuleVersion // \"\"" "$validated") || return 1
            # The manifest as the server stores it: extension.json plus the sha256 of the jar (ExtensionPackageStore.upsert).
            manifest=$(jq -c --arg sha "$sha" ".[$i].manifest + {jarSha256: \$sha}" "$validated") || return 1
            printf 'p%s_tree=%s\0p%s_signed=%s\0p%s_key=%s\0p%s_min=%s\0p%s_manifest=%s\0' "$i" "$tree" "$i" "$signed" "$i" "$key" "$i" "$min" "$i" "$manifest"
        fi
    done
}

# The inverse of the registration, from rows.tsv (bms_package_rows_tsv): the values the rows had before. One transaction; a row
# that is not there any more is not an error. NULL ({null}) comes back as NULL.
bms_package_restore_sql() {
    local rows=$1 kind i=0
    # Variable [2] of record [1] as NULL when it is the sentinel.
    nullable() { printf "NULLIF(:'r%s_%s', '{null}')" "$1" "$2"; }
    printf 'BEGIN;\nSET LOCAL search_path = pg_catalog, pg_temp;\n'
    while IFS=$'\t' read -r kind _; do
        [[ -n $kind ]] || continue
        case $kind in
            module)
                printf "UPDATE public.server_modules SET version = :'r%s_version', package_url = %s, package_sha256 = %s, installed_package_path = %s WHERE module_id = :'r%s_id';\n" \
                    "$i" "$(nullable "$i" url)" "$(nullable "$i" sha)" "$(nullable "$i" path)" "$i" ;;
            extension)
                printf "UPDATE public.server_extensions SET version = :'r%s_version', min_module_version = %s, source_url = :'r%s_url', package_sha256 = %s, signed = (:'r%s_signed')::boolean, key_id = %s, installed_package_path = :'r%s_path', manifest = (:'r%s_manifest')::jsonb, updated_at = (:'r%s_updated')::timestamptz WHERE id = :'r%s_id';\n" \
                    "$i" "$(nullable "$i" min)" "$i" "$(nullable "$i" sha)" "$i" "$(nullable "$i" key)" "$i" "$i" "$i" "$i" ;;
            *) unset -f nullable; return 1 ;;
        esac
        i=$((i + 1))
    done < "$rows"
    printf 'COMMIT;\n'
    unset -f nullable
}

# The -v variables of the restore script (NUL-terminated name=value), decoding the base64 fields of the extensions.
bms_package_restore_args() {
    local rows=$1 i=0 kind id version min url sha signed key path manifest updated a b c d e f g h
    while IFS=$'\t' read -r kind id version a b c d e f g h; do
        [[ -n $kind ]] || continue
        case $kind in
            module)
                # module id version package_url package_sha256 installed_package_path
                url=$a sha=$b path=$c
                printf 'r%s_id=%s\0r%s_version=%s\0r%s_url=%s\0r%s_sha=%s\0r%s_path=%s\0' "$i" "$id" "$i" "$version" "$i" "$url" "$i" "$sha" "$i" "$path" ;;
            extension)
                # extension id version min_module_version source_url package_sha256 signed key_id(b64) installed_package_path manifest(b64) updated_at
                min=$a url=$b sha=$c signed=$d key=$e path=$f manifest=$g updated=$h
                [[ $key == "$BMS_NULL" ]] || key=$(printf '%s' "$key" | base64 -d) || return 1
                manifest=$(printf '%s' "$manifest" | base64 -d) || return 1
                printf 'r%s_id=%s\0r%s_version=%s\0r%s_min=%s\0r%s_url=%s\0r%s_sha=%s\0r%s_signed=%s\0r%s_key=%s\0r%s_path=%s\0r%s_manifest=%s\0r%s_updated=%s\0' \
                    "$i" "$id" "$i" "$version" "$i" "$min" "$i" "$url" "$i" "$sha" "$i" "$signed" "$i" "$key" "$i" "$path" "$i" "$manifest" "$i" "$updated" ;;
            *) return 1 ;;
        esac
        i=$((i + 1))
    done < "$rows"
}

# Whether restore-rows.sh could be executed with these values: it passes every one as one argument of psql, and Linux refuses an
# argument over 128 KiB (MAX_ARG_STRLEN) and a whole command line over a fraction of the stack limit (E2BIG). Neither is seen by
# `bash -n`, and either would only fail inside a rollback. At most 100000 bytes per argument and 900000 in all. Argument: rows.tsv.
bms_package_restore_args_ok() {
    local LC_ALL=C rows=$1 tmp item longest=0 total=0
    tmp=$(mktemp) || return 1
    if ! bms_package_restore_args "$rows" > "$tmp"; then rm -f -- "$tmp"; return 1; fi
    while IFS= read -r -d '' item; do
        (( ${#item} <= longest )) || longest=${#item}
        total=$((total + ${#item} + 8))
    done < "$tmp"
    rm -f -- "$tmp"
    (( longest <= 100000 && total <= 900000 ))
}

# The Core API gate (A2). A Core that raises CoreApiSince (platform/health/CoreApi.kt) does not load the packages built for an older one, and
# the pinned code of those packages does not compile against it: they have to be recompiled from the release tree (--packages-from-release).
# CoreApiSince in the text of CoreApi.kt on stdin, or nothing when it is null or the text has none.
bms_core_api_since_text() {
    LC_ALL=C sed -nE 's/^val CoreApiSince: String\? = "([0-9]+\.[0-9]+\.[0-9]+)"[[:space:]]*$/\1/p' | head -n 1 || true
}
# Whether [installed] is a version below [since] (both X.Y.Z).
bms_version_below() {
    valid_package_version "${1:-}" && valid_package_version "${2:-}" || return 1
    [[ $1 != "$2" && $(printf '%s\n%s\n' "$1" "$2" | LC_ALL=C sort -V | head -n 1) == "$1" ]]
}
# The version of the Core installed in the distribution [dist] (its lib/server-X.Y.Z.jar). Status 1, and nothing, when there is none or there
# are two.
bms_installed_core_version() {
    local lib=$1/lib jar name version found=''
    [[ -d $lib && ! -L $lib ]] || return 1
    for jar in "$lib"/server-*.jar; do
        [[ -f $jar && ! -L $jar ]] || continue
        name=${jar##*/}
        version=${name#server-}
        version=${version%.jar}
        valid_package_version "$version" || continue
        [[ -z $found ]] || return 1
        found=$version
    done
    [[ -n $found ]] || return 1
    printf '%s\n' "$found"
}

# Whether the packages must be recompiled from the release tree: the Core installed in [dist] is older than the CoreApiSince of the commit being
# installed. It fails closed: a gate that cannot be evaluated is never taken as "does not apply".
#   status 0  required: prints "<installed> <since>"
#   status 1  does not apply: the commit has no CoreApi.kt (an older version) or declares null, or Core installed is not older; also, only in
#             the rehearsal (--rehearse, a host that may have no installed server), an installed version that cannot be read
#   status 2  cannot be known: prints the reason on one line (the commit or its CoreApi.kt cannot be read, CoreApiSince is neither null nor
#             X.Y.Z, or the installed Core version cannot be read outside the rehearsal)
package_release_required() {
    local api_path=server/src/main/kotlin/com/ideasdeveloper/bms/server/platform/health/CoreApi.kt text since installed
    git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" cat-file -e "$BUILD_SHA^{commit}" 2>/dev/null || {
        printf 'No se pudo leer el commit a instalar en el arbol de confianza: no se sabe si exige un Core mas nuevo (CoreApiSince).\n'
        return 2
    }
    git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" cat-file -e "$BUILD_SHA:$api_path" 2>/dev/null || return 1
    text=$(git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" show "$BUILD_SHA:$api_path" 2>/dev/null) || {
        printf 'No se pudo leer CoreApi.kt del commit a instalar: no se sabe si exige un Core mas nuevo (CoreApiSince).\n'
        return 2
    }
    since=$(bms_core_api_since_text <<< "$text")
    if [[ -z $since ]]; then
        LC_ALL=C grep -qE '^val CoreApiSince: String\? = null[[:space:]]*$' <<< "$text" && return 1
        printf 'No se pudo leer CoreApiSince de CoreApi.kt del commit a instalar (ni null ni X.Y.Z): no se sabe si exige un Core mas nuevo.\n'
        return 2
    fi
    installed=$(bms_installed_core_version "${1:-$APP_RUNTIME_DIR}") || {
        [[ ${REHEARSE:-false} != true ]] || return 1
        printf 'No se pudo leer la version del Core instalado (lib/server-X.Y.Z.jar de %s) y este commit exige CoreApiSince %s: no se sabe si los paquetes instalados cargan. No se cambio nada.\n' "${1:-$APP_RUNTIME_DIR}" "$since"
        return 2
    }
    bms_version_below "$installed" "$since" || return 1
    printf '%s %s\n' "$installed" "$since"
}
# END packages

# BEGIN packages-system (scripts/ubuntu/tests/update_packages_test.sh and rollback_test.sh run these functions with the database and the
# service user replaced by stand-ins)
# --- Packages: recompiled before the stop, installed after the swap, restored by the rollback (C0.9) -----------------------
# Everything below touches the system; the pure checks it uses are in the packages block above. The order:
#   step 0   plan_packages            reads server_modules, server_extensions and the unsigned authorizations (read-only),
#                                     validates every value, writes plan.json; an extension from a ZIP or a URL stops here
#   step 1b  build_packages           PackageRebuildCli as the build user, with the service still running; any FAIL stops here
#   step 2   backup_packages          server-modules/ and server-extensions/ into the backup
#   step 3   capture_package_rows     (service stopped) the plan is read again and must be the same; the rows as they are go to
#                                     rows.tsv, with the script that puts them back
#   step 4b  install_packages         the jars and the rows, in one transaction
#   rollback rollback_packages        the folders of those packages and the rows come back
PACKAGE_MODE=installed
readonly PACKAGE_PLAN_DIR=$APP_DIR/package-plan
# A1: what the build user cannot touch. Before any package code runs (PackageRebuildCli compiles and loads packages as the build
# user), root makes its own copy of the Core's distribution (and, in release mode, of the packages' sources from the root mirror);
# the CLI runs from those copies and step 4 installs exactly that copy, after checking its digest again.
readonly PACKAGE_DIST_DIR=$APP_DIR/package-dist
readonly PACKAGE_TREE_DIR=$APP_DIR/package-tree
FROZEN_DIST_DIGEST=''
FROZEN_TREE_DIGEST=''
# What PackageRebuildCli runs from (--dist, --tree); build_packages points them at the frozen copies, the rehearsal (which installs
# nothing) leaves them empty and uses the build tree.
PACKAGE_CLI_DIST=''
PACKAGE_CLI_TREE=''
PACKAGE_WORK_DIR=''
# Temporary tree of the package rehearsal (--rehearse): removed at the end of it and on any exit.
REHEARSE_TREE=''
PACKAGE_COUNT=0
PACKAGES_CHANGED=false
# What the server writes when it has started, and what the check of this update decided.
readonly PACKAGE_HEALTH_FILE=$APP_DIR/server-modules/package-health.json
SMOKE_VERDICT=''
CORE_NEW_VERSION=''

# The version of the Core of the commit being installed (server/build.gradle.kts of that commit), read from the root tree.
package_core_version() {
    local text version
    text=$(git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" show "$BUILD_SHA:server/build.gradle.kts" 2>/dev/null) || return 1
    version=$(sed -nE 's/^version = "([0-9]+\.[0-9]+\.[0-9]+)"$/\1/p' <<< "$text" | head -n 1)
    valid_package_version "$version" || return 1
    printf '%s\n' "$version"
}

# Whether the control database has the table [name] of schema public (fixed names only).
package_table_exists() {
    [[ $(bms_pg_query "$CONTROL_DB" -c "SELECT pg_catalog.to_regclass('public.$1') IS NOT NULL") == t ]]
}

# What the control database holds about installed packages, as JSON lines in [dir] (read-only transaction, the one transport and
# the one set of psql flags of db-roles.sh): modules.jsonl, extensions.jsonl, hashes.jsonl.
read_package_rows() {
    local dir=$1
    : > "$dir/modules.jsonl"
    : > "$dir/extensions.jsonl"
    : > "$dir/hashes.jsonl"
    # A server older than the extensions (control V011) has no such tables: nothing installed there.
    package_table_exists server_modules || return 0
    bms_pg_query "$CONTROL_DB" > "$dir/modules.jsonl" <<'SQL' || return 1
SET default_transaction_read_only = on;
SET search_path = pg_catalog, pg_temp;
SELECT json_build_object('id', module_id, 'version', version, 'url', package_url, 'sha', package_sha256, 'path', installed_package_path)::text
FROM public.server_modules WHERE NOT locked AND installed_package_path LIKE '%.jar' ORDER BY module_id;
SQL
    package_table_exists server_extensions || return 0
    bms_pg_query "$CONTROL_DB" > "$dir/extensions.jsonl" <<'SQL' || return 1
SET default_transaction_read_only = on;
SET search_path = pg_catalog, pg_temp;
SELECT json_build_object('id', id, 'module', module_id, 'version', version, 'min', min_module_version, 'type', source_type, 'url', source_url,
    'sha', package_sha256, 'signed', signed, 'key', key_id, 'path', installed_package_path, 'manifest', manifest,
    'updated', to_char(updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))::text
FROM public.server_extensions
WHERE status IN ('installed', 'pending_restart') AND source_type IN ('github', 'zip', 'url') AND installed_package_path IS NOT NULL ORDER BY id;
SQL
    package_table_exists extension_unsigned_authorizations || return 0
    bms_pg_query "$CONTROL_DB" > "$dir/hashes.jsonl" <<'SQL' || return 1
SET default_transaction_read_only = on;
SET search_path = pg_catalog, pg_temp;
SELECT json_build_object('sha', package_sha256, 'module', starts_with(source_url, 'module-commit:'))::text
FROM public.extension_unsigned_authorizations ORDER BY id;
SQL
}

# plan.json for [file]: from [dir]'s JSON lines (read_package_rows). Prints the problems on stderr; status 1 if there are any.
package_plan_into() {
    local dir=$1 file=$2 enforced=true catalog
    [[ $(config_value MODULE_SIGNATURE_ENFORCED) != false ]] || enforced=false
    catalog=$(bms_package_catalog_path "$(config_value MODULE_CATALOG_URL)")
    bms_package_plan_build "$dir/modules.jsonl" "$dir/extensions.jsonl" "$dir/hashes.jsonl" "$CORE_NEW_VERSION" "$enforced" "$catalog" "$APP_DIR" "$PACKAGE_MODE" > "$file"
}

# The plan of what to recompile, into PACKAGE_WORK_DIR (a new root-only directory): plan.json, CORE_NEW_VERSION, PACKAGE_COUNT. Changes
# nothing else. Prints every problem on stderr, one line each, and returns 1 (step 0 stops the update on it, the rehearsal reports it).
package_plan_core() {
    local root_setting api_gate gate_status=0
    # A2: from an older Core than the CoreApiSince of this commit the installed packages cannot be recompiled from the code they are pinned to, so
    # --packages-from-release is not optional. Launched by hand it is turned on here (step 0, before anything is stopped) and said. Launched by the
    # panel (--non-interactive) nobody reads that notice and the owner must run the rehearsal first, so it fails and asks for the SSH way. A gate that
    # cannot be evaluated fails too (nothing is stopped yet).
    if [[ $PACKAGES_FROM_RELEASE != true ]]; then
        api_gate=$(package_release_required) || gate_status=$?
        if (( gate_status == 2 )); then
            printf '%s\n' "$api_gate" >&2
            return 1
        elif (( gate_status == 0 )); then
            if [[ $NON_INTERACTIVE == true ]]; then
                printf 'El Core instalado (%s) es anterior a CoreApiSince %s de este commit: los paquetes se recompilan desde el arbol de esta version y eso no se activa solo desde la app. Ejecuta por SSH, como root: bash preflight.sh --packages-from-release y despues bash update.sh --packages-from-release (CRM_EXTENSION_API.md C0.9).\n' "${api_gate%% *}" "${api_gate##* }" >&2
                return 1
            fi
            PACKAGES_FROM_RELEASE=true
            printf 'El Core instalado (%s) es anterior a CoreApiSince %s de este commit: los paquetes instalados se recompilan desde el arbol de esta version (--packages-from-release). Sus autorizaciones sin firma deben incluir los hashes nuevos (CRM_EXTENSION_API.md C0.9).\n' "${api_gate%% *}" "${api_gate##* }"
        fi
    fi
    [[ $PACKAGES_FROM_RELEASE != true ]] || PACKAGE_MODE=release
    root_setting=$(config_value MODULE_PACKAGES_ROOT)
    if [[ -n $root_setting && $root_setting != "$APP_DIR/server-modules" ]]; then
        printf 'MODULE_PACKAGES_ROOT de server.env (%s) no es %s/server-modules: no se sabe donde dejar los paquetes recompilados.\n' "$root_setting" "$APP_DIR" >&2
        return 1
    fi
    CORE_NEW_VERSION=$(package_core_version) || { printf 'No se pudo leer la version del Core de server/build.gradle.kts del commit.\n' >&2; return 1; }
    PACKAGE_WORK_DIR=$(mktemp -d -p "$ROOT_STATE_DIR" packages.XXXXXX) || { printf 'No se pudo crear el directorio de trabajo de los paquetes.\n' >&2; return 1; }
    chmod 700 "$PACKAGE_WORK_DIR"
    read_package_rows "$PACKAGE_WORK_DIR" || { printf 'No se pudieron leer los paquetes instalados (server_modules, server_extensions).\n' >&2; return 1; }
    package_plan_into "$PACKAGE_WORK_DIR" "$PACKAGE_WORK_DIR/plan.json" || return 1
    PACKAGE_COUNT=$(jq '(.modules | length) + (.extensions | length)' "$PACKAGE_WORK_DIR/plan.json") || { printf 'plan.json de paquetes ilegible.\n' >&2; return 1; }
    (( PACKAGE_COUNT > 0 )) || return 0
    # What would fail AFTER the stop, found now: the folders step 4b writes into, and the rows step 3 saves for the rollback.
    package_folders_check "$PACKAGE_WORK_DIR/plan.json" || return 1
    bms_package_rows_tsv "$PACKAGE_WORK_DIR/modules.jsonl" "$PACKAGE_WORK_DIR/extensions.jsonl" "$PACKAGE_WORK_DIR/plan.json" "$APP_DIR" > "$PACKAGE_WORK_DIR/rows.check.tsv" || {
        printf 'Las filas de paquetes no se podrian guardar para la vuelta atras (ver arriba).\n' >&2
        return 1
    }
    bms_package_restore_args_ok "$PACKAGE_WORK_DIR/rows.check.tsv" || {
        printf 'Los valores de las filas de paquetes no caben en la linea de comandos de restore-rows.sh (limite de argumentos de Linux: 100000 bytes por valor): la vuelta atras no podria ejecutarse.\n' >&2
        return 1
    }
    package_build_user_check || return 1
}

# With BMS_BUILD_USER=bms (compiling as the service user) the service that is still running owns the build tree and the
# stage: it could swap a file for a FIFO or change a jar between root's checks and its copies, and its processes
# cannot be killed. So packages are not recompiled that way (B7). Prints the reason on stderr; status 1 when it applies.
package_build_user_check() {
    [[ $(config_value BMS_BUILD_USER) != bms ]] && return 0
    printf 'BMS_BUILD_USER=bms (se compila con el usuario del servicio) no permite recompilar paquetes: el servicio en marcha podria cambiar lo compilado entre las comprobaciones de root y su copia. Quita BMS_BUILD_USER de /etc/bms/server.env (se usa el usuario bms-build) o desinstala los paquetes.\n' >&2
    return 1
}

# The folder of every package of [plan] (server-modules/<id>/ or server-extensions/<id>/) must exist as a real directory, not a
# link: step 4b installs the jar there, after the stop, and the plan only validates the text of the path.
package_folders_check() {
    local kind id version folder dir failed=0
    while IFS=$'\t' read -r kind id version; do
        [[ -n $kind ]] || continue
        folder=server-modules
        [[ $kind == module ]] || folder=server-extensions
        dir=$APP_DIR/$folder/$id
        if [[ ! -d $dir || -L $dir || $(realpath -e -- "$dir" 2>/dev/null) != "$dir" ]]; then
            printf 'La carpeta %s del paquete %s/%s no existe o no es un directorio normal (el paquete no se podria instalar).\n' "$dir" "$kind" "$id" >&2
            failed=1
        fi
    done < <(bms_package_plan_items "$1")
    (( failed == 0 ))
}

# Publishes plan.json where the build user can read it: a root-owned directory and file (identifiers only, no secrets).
publish_package_plan() {
    install -d -m 755 -o root -g root "$PACKAGE_PLAN_DIR"
    install -m 644 -o root -g root "$PACKAGE_WORK_DIR/plan.json" "$PACKAGE_PLAN_DIR/plan.json"
}

# Step 0. Stops the update, with nothing changed, for anything that cannot be recompiled.
plan_packages() {
    local err problems
    require_package_tools
    err=$(mktemp -p "$ROOT_STATE_DIR" planerr.XXXXXX) || die 'No se pudo crear un archivo temporal. No se cambio nada.'
    if ! package_plan_core 2> "$err"; then
        problems=$(sed 's/^/  - /' "$err" | head -n 40)
        rm -f -- "$err"
        die "No se pueden recompilar todos los paquetes instalados:
$problems
No se cambio nada."
    fi
    rm -f -- "$err"
    publish_package_plan
    printf 'Paquetes instalados a recompilar (%s): %s\n' "$PACKAGE_MODE" "$PACKAGE_COUNT"
}

# The class PackageRebuildCli (C0.8) runs from. A release that predates it (or a build that left it out) has no such class in
# its distribution: that is a missing tool, not a package that does not compile, and it is reported as such.
PACKAGE_CLI_CLASS=com.ideasdeveloper.bms.server.platform.packages.PackageRebuildCliKt

# Whether the distribution [dist] holds PackageRebuildCli: some jar of dist/lib lists its class (the names inside a jar are not
# compressed, so a plain search finds the entry without running anything of the build).
package_cli_present() {
    local dist=$1 jar entry=${PACKAGE_CLI_CLASS//./\/}.class
    [[ -d $dist/lib && ! -L $dist/lib ]] || return 1
    while IFS= read -r -d '' jar; do
        if timeout 60 grep -aFq -- "$entry" "$jar" 2>/dev/null; then return 0; fi
    done < <(find "$dist/lib" -maxdepth 1 -type f -name '*.jar' -print0 2>/dev/null)
    return 1
}

# Whether the log [file] of a run says that java could not find or load the CLI's class.
package_cli_class_missing() {
    grep -Eq 'ClassNotFoundException|NoClassDefFoundError|Could not find or load main class' "$1" 2>/dev/null
}

# Seconds a PackageRebuildCli run may last: BMS_PACKAGE_CLI_TIMEOUT when it is a number (1 to 999999), else 5400.
package_cli_limit() {
    local limit=${BMS_PACKAGE_CLI_TIMEOUT:-5400}
    bms_ascii_match "$limit" '^[1-9][0-9]{0,5}$' || limit=5400
    printf '%s\n' "$limit"
}

# The command line of PackageRebuildCli (C0.8) for [mode] and [out] (a directory of the build user's), run as the build user with
# a clean environment, its output cleaned of control characters. A run that lasts more than package_cli_limit seconds is stopped
# (status 124 or 137). It runs from PACKAGE_CLI_DIST and PACKAGE_CLI_TREE (the frozen copies of root, A1) or, when they are not set,
# from the build tree. Arguments: out mode [--check].
run_package_cli() {
    local out=$1 mode=$2 dist=${PACKAGE_CLI_DIST:-$BUILD_DIR/server/build/install/server} tree=${PACKAGE_CLI_TREE:-$BUILD_DIR} args limit
    shift 2
    limit=$(package_cli_limit)
    args=(--plan "$PACKAGE_PLAN_DIR/plan.json" --out "$out" --dist "$dist" --mode "$mode")
    [[ $mode != release ]] || args+=(--tree "$tree")
    ( cd "$BUILD_DIR" && runuser -u "$BUILD_USER" -- env -i \
        PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 HOME="$BUILD_HOME" JAVA_HOME="$UPDATE_JAVA_HOME" \
        timeout --kill-after=30 "$limit" "$UPDATE_JAVA_HOME/bin/java" -Xmx512m -Dfile.encoding=UTF-8 -cp "$dist/lib/*" \
        "$PACKAGE_CLI_CLASS" "${args[@]}" "$@" ) 2>&1 | bms_clean_log
}

# --- A1: the frozen copies --------------------------------------------------------------------------------------------------
# A digest of the directory [dir]: type, mode, owner and path of every entry below it, and the sha256 of every file. It fails when
# there is anything but regular files and directories (a link, a FIFO, a device) or when any step fails. Prints 64 hex characters.
bms_tree_digest() {
    local dir=$1 listing
    [[ -d $dir && ! -L $dir ]] || return 1
    [[ -z $(find "$dir" -mindepth 1 ! -type f ! -type d -print -quit 2>/dev/null) ]] || return 1
    listing=$(
        set -o pipefail
        cd -- "$dir" || exit 1
        { find . -mindepth 1 -printf '%y %m %U:%G %p\n' && find . -mindepth 1 -type f -exec sha256sum -- {} +; } | LC_ALL=C sort
    ) || return 1
    printf '%s\n' "$listing" | sha256sum | awk '{ print $1 }'
}

# Right after :server:installDist and before any package code runs (the processes of the build user are gone): root copies the Core's
# distribution into PACKAGE_DIST_DIR (root-owned, not writable by anyone else) through copy_dist_as_bms, which refuses links and
# special files, and records its digest. Package code that runs inside PackageRebuildCli (compilers, loaders) can then change nothing
# of what root installs in step 4. Disk: this copy, the tar copy_dist_as_bms makes on the way and the later copy into the install
# directory are in the space check (check_update_space).
freeze_server_dist() {
    local src=$BUILD_DIR/server/build/install/server
    [[ -x $src/bin/server && -d $src/lib && ! -L $src && ! -L $src/lib ]] || die 'No se genero la distribucion del servidor. No se cambio nada.'
    rm -rf --one-file-system -- "$PACKAGE_DIST_DIR" || die "No se pudo borrar $PACKAGE_DIST_DIR. No se cambio nada."
    install -d -m 755 -o root -g root -- "$PACKAGE_DIST_DIR" || die "No se pudo crear $PACKAGE_DIST_DIR. No se cambio nada."
    copy_dist_as_bms "$src" "$PACKAGE_DIST_DIR" "$BUILD_USER"
    chown -R root:root -- "$PACKAGE_DIST_DIR" || die "No se pudo dejar $PACKAGE_DIST_DIR como de root. No se cambio nada."
    chmod -R a+rX -- "$PACKAGE_DIST_DIR" || die "No se pudieron dar permisos de lectura en $PACKAGE_DIST_DIR. No se cambio nada."
    chmod -R go-w -- "$PACKAGE_DIST_DIR" || die "No se pudo quitar la escritura en $PACKAGE_DIST_DIR. No se cambio nada."
    [[ -x $PACKAGE_DIST_DIR/bin/server && -d $PACKAGE_DIST_DIR/lib ]] || die "La copia de la distribucion en $PACKAGE_DIST_DIR esta incompleta. No se cambio nada."
    FROZEN_DIST_DIGEST=$(bms_tree_digest "$PACKAGE_DIST_DIR") || die "No se pudo calcular la huella de $PACKAGE_DIST_DIR. No se cambio nada."
    [[ -n $FROZEN_DIST_DIGEST ]] || die "No se pudo calcular la huella de $PACKAGE_DIST_DIR. No se cambio nada."
}

# Release mode only: the sources of the packages (modules/ and extensions/) come from root's own mirror at the commit, not from the
# build tree (where the build user and the package code could change them), into PACKAGE_TREE_DIR, read-only for everyone else.
freeze_release_tree() {
    local archive path paths=()
    [[ $PACKAGE_MODE == release ]] || return 0
    (( PACKAGE_COUNT > 0 )) || return 0
    for path in modules extensions; do
        if git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" cat-file -e "$BUILD_SHA:$path" 2>/dev/null; then paths+=("$path"); fi
    done
    (( ${#paths[@]} > 0 )) || die "El commit $BUILD_SHA no trae modules/ ni extensions/ para recompilar los paquetes. No se cambio nada."
    archive=$(mktemp -p "$ROOT_STATE_DIR" tree.XXXXXX.tar) || die 'No se pudo crear un archivo temporal para las fuentes de los paquetes. No se cambio nada.'
    chmod 600 -- "$archive"
    if ! git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" archive --format=tar "$BUILD_SHA" -- "${paths[@]}" > "$archive"; then
        rm -f -- "$archive"
        die 'No se pudieron extraer las fuentes de los paquetes del espejo de root. No se cambio nada.'
    fi
    rm -rf --one-file-system -- "$PACKAGE_TREE_DIR" || { rm -f -- "$archive"; die "No se pudo borrar $PACKAGE_TREE_DIR. No se cambio nada."; }
    install -d -m 755 -o root -g root -- "$PACKAGE_TREE_DIR" || { rm -f -- "$archive"; die "No se pudo crear $PACKAGE_TREE_DIR. No se cambio nada."; }
    if ! bms_extract_checked "$archive" "$PACKAGE_TREE_DIR"; then
        rm -f -- "$archive"
        die 'Las fuentes de los paquetes del commit contienen enlaces, archivos especiales o rutas no permitidas. No se cambio nada.'
    fi
    rm -f -- "$archive"
    if ! { chown -R root:root -- "$PACKAGE_TREE_DIR" && chmod -R a+rX -- "$PACKAGE_TREE_DIR" && chmod -R go-w -- "$PACKAGE_TREE_DIR"; }; then
        die "No se pudieron ajustar los permisos de $PACKAGE_TREE_DIR. No se cambio nada."
    fi
    FROZEN_TREE_DIGEST=$(bms_tree_digest "$PACKAGE_TREE_DIR") || die "No se pudo calcular la huella de $PACKAGE_TREE_DIR. No se cambio nada."
}

# The frozen copies are what they were when they were made (nobody wrote in them while package code ran). [what] says when.
verify_frozen_copies() {
    local what=$1
    [[ -n $FROZEN_DIST_DIGEST && -d $PACKAGE_DIST_DIR ]] || die 'No hay distribucion congelada (error interno).'
    [[ $(bms_tree_digest "$PACKAGE_DIST_DIR") == "$FROZEN_DIST_DIGEST" ]] ||
        die "La copia congelada de la distribucion ($PACKAGE_DIST_DIR) cambio $what: no se usa nada de lo compilado. No se cambio nada."
    if [[ $PACKAGE_MODE == release ]]; then
        [[ -n $FROZEN_TREE_DIGEST && $(bms_tree_digest "$PACKAGE_TREE_DIR") == "$FROZEN_TREE_DIGEST" ]] ||
            die "La copia congelada de las fuentes de los paquetes ($PACKAGE_TREE_DIR) cambio $what: no se usa nada de lo compilado. No se cambio nada."
    fi
}

# Step 4: the new distribution is the frozen copy (not the build tree) after its digest is checked once more, and the copy has the same
# digest. [dest] is the empty root-owned directory the release is assembled in. The frozen copy is removed afterwards (its space).
deploy_frozen_dist() {
    local dest=$1 copy
    verify_frozen_copies 'antes de instalarla'
    cp -a -- "$PACKAGE_DIST_DIR/." "$dest/" || die "No se pudo copiar la distribucion congelada a $dest."
    copy=$(bms_tree_digest "$dest") || die "No se pudo calcular la huella de $dest."
    [[ $copy == "$FROZEN_DIST_DIGEST" ]] || die "La distribucion copiada a $dest no es la congelada (la huella no coincide)."
    rm -rf --one-file-system -- "$PACKAGE_DIST_DIR" || warn "No se pudo borrar $PACKAGE_DIST_DIR: borralo a mano."
}

# What would fail after the stop, checked in step 1b on the packages just compiled (result.json passed bms_package_results_check): the
# folder and the file every jar goes to (a regular file or nothing, never a link or a FIFO) and the disk it needs, with the copy of
# the installed packages that step 2 makes. Prints each problem on stderr; status 1 if there is any. Changes nothing.
package_install_precheck() {
    local validated=$PACKAGE_WORK_DIR/validated.json count i kind id name folder dir jar size jar_bytes=0 backup_bytes=0 failed=0 kb
    count=$(jq 'length' "$validated") || return 1
    for ((i = 0; i < count; i++)); do
        kind=$(jq -r ".[$i].kind" "$validated") || return 1
        id=$(jq -r ".[$i].id" "$validated") || return 1
        name=$(jq -r ".[$i].jarName" "$validated") || return 1
        folder=server-modules
        [[ $kind == module ]] || folder=server-extensions
        dir=$APP_DIR/$folder/$id
        if [[ ! -d $dir || -L $dir || $(realpath -e -- "$dir" 2>/dev/null) != "$dir" ]]; then
            printf 'La carpeta %s del paquete %s/%s no existe o no es un directorio normal (el paquete no se podria instalar).\n' "$dir" "$kind" "$id" >&2
            failed=1
            continue
        fi
        if [[ -e $dir/$name || -L $dir/$name ]] && [[ ! -f $dir/$name || -L $dir/$name ]]; then
            printf '%s no es un archivo normal (un enlace, una FIFO u otra cosa): el jar de %s/%s no se podria instalar.\n' "$dir/$name" "$kind" "$id" >&2
            failed=1
        fi
        jar=$PACKAGE_WORK_DIR/jars/$kind-$id.jar
        size=$(stat -c %s -- "$jar" 2>/dev/null) || size=''
        if ! bms_ascii_match "$size" '^[0-9]{1,12}$'; then printf 'No se pudo medir el jar de %s/%s.\n' "$kind" "$id" >&2; failed=1; continue; fi
        jar_bytes=$((jar_bytes + size))
    done
    (( failed == 0 )) || return 1
    for folder in server-modules server-extensions; do
        [[ -d $APP_DIR/$folder ]] || continue
        kb=$(du -sk -- "$APP_DIR/$folder" 2>/dev/null | awk '{ print $1 }')
        bms_ascii_match "$kb" '^[0-9]{1,12}$' || { printf 'No se pudo medir %s.\n' "$APP_DIR/$folder" >&2; return 1; }
        backup_bytes=$((backup_bytes + kb * 1024))
    done
    PACKAGE_JAR_BYTES=$jar_bytes
    PACKAGE_BACKUP_BYTES=$backup_bytes
    # The new jars go next to the old ones (each one under a temporary name first), and step 2 copies both folders into the backup.
    bms_space_needs_ok "$APP_DIR" "$jar_bytes" "$BACKUP_ROOT" "$backup_bytes" ||
        { printf 'No hay espacio libre suficiente para los jars nuevos (%s MiB en %s) y la copia de los paquetes instalados (%s MiB en %s), con 2 GiB de margen en cada sistema de archivos.\n' \
            "$((jar_bytes / 1048576 + 1))" "$APP_DIR" "$((backup_bytes / 1048576 + 1))" "$BACKUP_ROOT" >&2; return 1; }
}

# Step 1b, after :server:installDist and freeze_server_dist, and before anything is stopped or copied: every installed package is
# recompiled against the new Core in the build tree. The CLI runs from root's frozen copy of the distribution (A1), which package code
# cannot change; the digest is checked again when it ends. A package that does not compile stops the update here (the service is
# still running and nothing has changed). The good jars are copied into the root-only work directory, where step 4b takes them from.
build_packages() {
    local stage=$BUILD_DIR/package-stage log=$BUILD_LOG_DIR/packages-$TARGET_COMMIT.log status=0
    (( PACKAGE_COUNT > 0 )) || { printf 'Paquetes: no hay paquetes instalados que recompilar.\n'; return 0; }
    [[ -n $FROZEN_DIST_DIGEST ]] || die 'La distribucion no se congelo antes de recompilar los paquetes (error interno). No se cambio nada.'
    PACKAGE_CLI_DIST=$PACKAGE_DIST_DIR
    PACKAGE_CLI_TREE=$PACKAGE_TREE_DIR
    verify_frozen_copies 'antes de recompilar'
    package_cli_present "$PACKAGE_DIST_DIR" ||
        die "La distribucion del Core nuevo no trae PackageRebuildCli (no hay ${PACKAGE_CLI_CLASS##*.} en $PACKAGE_DIST_DIR/lib): este commit no puede recompilar los paquetes instalados. No se cambio nada."
    printf 'Recompilando los paquetes instalados contra el Core %s (modo %s, uno detras de otro)...\n' "$CORE_NEW_VERSION" "$PACKAGE_MODE"
    run_package_cli "$stage" "$PACKAGE_MODE" | tee -- "$log" || status=$?
    stop_build_user_processes
    verify_frozen_copies 'mientras se recompilaban los paquetes'
    case $status in
        0) ;;
        1)
            # A FAIL of a package first: its log holds the compiler's output, which can mention a missing class.
            if grep -q '^FAIL paquete ' "$log"; then
                die "Algun paquete no compila contra el Core nuevo; no se cambio nada:
$(grep '^FAIL paquete ' "$log" | head -n 20 | sed 's/^/  - /')"
            elif package_cli_class_missing "$log"; then
                die "PackageRebuildCli no se pudo cargar (falta su clase en la distribucion). No se recompilo ningun paquete. No se cambio nada. Log: $log"
            fi
            die "PackageRebuildCli termino con el codigo 1 sin informar de ningun paquete (error interno). No se cambio nada. Log: $log" ;;
        124|137) die "PackageRebuildCli supero el tiempo maximo ($(package_cli_limit) s) y se detuvo. No se cambio nada. Log: $log" ;;
        *) die "PackageRebuildCli termino con el codigo $status (uso o error interno): no se recompilo ningun paquete. No se cambio nada. Log: $log" ;;
    esac
    if ! bms_package_results_check "$stage/result.json" "$PACKAGE_WORK_DIR/plan.json" "$PACKAGE_MODE" "$stage" "$PACKAGE_WORK_DIR" 2> "$PACKAGE_WORK_DIR/results.err"; then
        die "El resultado de la recompilacion de paquetes no es valido:
$(sed 's/^/  - /' "$PACKAGE_WORK_DIR/results.err" | head -n 40)
No se cambio nada."
    fi
    # Everything step 4b could still trip over once the service is stopped, found now (B2): the destination of every jar and the disk.
    if ! package_install_precheck 2> "$PACKAGE_WORK_DIR/precheck.err"; then
        die "Los paquetes recompilados no se podrian instalar:
$(sed 's/^/  - /' "$PACKAGE_WORK_DIR/precheck.err" | head -n 20)
No se cambio nada."
    fi
    printf 'Paquetes recompilados y comprobados: %s.\n' "$PACKAGE_COUNT"
}

# The package folders belong to the service user, who could put a link where root is about to write or remove. That cannot
# happen while no process of that user runs: after the stop, and before root touches those folders (step 4b, the rollback),
# pgrep -u must find nothing (status 1; 2 is an error and does not count as idle).
SERVICE_USER=bms
service_user_idle() {
    local st=0
    pgrep -u "$SERVICE_USER" >/dev/null 2>&1 || st=$?
    (( st == 1 ))
}

# With the service stopped no process of the service user is legitimate: what is still there (a detached git gc or maintenance of the
# source copy, a helper that outlived the unit) is killed, again and again for up to [seconds] (default 10) until there is none, because
# it could put a link where root is about to write (M1). Status 1 if some are left. Call it only after "systemctl stop".
stop_service_user_processes() {
    local tries=$(( ${1:-10} * 5 ))
    while :; do
        pkill -KILL -u "$SERVICE_USER" >/dev/null 2>&1 || true
        if service_user_idle; then return 0; fi
        (( tries-- > 0 )) || return 1
        sleep 0.2
    done
}

# Step 2 (service still running): the folders of installed packages, as they are now, into the backup.
backup_packages() {
    local folder
    (( PACKAGE_COUNT > 0 )) || return 0
    install -d -m 700 -o root -g root "$BACKUP_DIR/packages"
    for folder in server-modules server-extensions; do
        [[ -d $APP_DIR/$folder ]] || continue
        cp -a -- "$APP_DIR/$folder" "$BACKUP_DIR/packages/" || die "No se pudo copiar $APP_DIR/$folder al respaldo. No se cambio nada."
    done
}

# Step 3, right after the stop (nothing writes to the database now): the installed packages must be exactly what the plan
# says (an install from the panel during the build would otherwise be overwritten or missed), and the rows that step 4b will
# change are saved in rows.tsv, with the script that puts them back (restore-rows.sh, which the rollback and the owner run).
capture_package_rows() {
    local dir=$BACKUP_DIR/packages arg script
    (( PACKAGE_COUNT > 0 )) || return 0
    stop_service_user_processes 10 || die "Siguen corriendo procesos de $SERVICE_USER despues de parar el servicio y de matarlos: no se tocan sus carpetas de paquetes (podrian haber puesto enlaces). Se vuelve a la version anterior."
    install -d -m 700 -o root -g root "$PACKAGE_WORK_DIR/after"
    read_package_rows "$PACKAGE_WORK_DIR/after" || die 'No se pudieron volver a leer los paquetes instalados con el servicio parado.'
    package_plan_into "$PACKAGE_WORK_DIR/after" "$PACKAGE_WORK_DIR/after/plan.json" 2> "$PACKAGE_WORK_DIR/after/plan.err" ||
        die 'Los paquetes instalados cambiaron durante la compilacion (se instalo o quito alguno). Se vuelve a la version anterior; ejecuta update.sh otra vez.'
    cmp -s "$PACKAGE_WORK_DIR/plan.json" "$PACKAGE_WORK_DIR/after/plan.json" ||
        die 'Los paquetes instalados cambiaron durante la compilacion (version, origen o autorizaciones). Se vuelve a la version anterior; ejecuta update.sh otra vez.'
    bms_package_rows_tsv "$PACKAGE_WORK_DIR/after/modules.jsonl" "$PACKAGE_WORK_DIR/after/extensions.jsonl" "$PACKAGE_WORK_DIR/plan.json" "$APP_DIR" > "$dir/rows.tsv" ||
        die 'No se pudieron guardar las filas de paquetes (valores no validos).'
    chmod 600 "$dir/rows.tsv"
    # restore-rows.sh must be executable by the kernel (E2BIG), not only parse: checked in step 0 too, and again on what was really read.
    bms_package_restore_args_ok "$dir/rows.tsv" || die 'Los valores de las filas de paquetes no caben en la linea de comandos de restore-rows.sh (limite de argumentos de Linux).'
    # The script that restores them: fixed SQL on stdin, every value a quoted -v argument.
    bms_package_restore_sql "$dir/rows.tsv" > "$dir/restore-rows.sql" || die 'No se pudo preparar el script de vuelta atras de las filas.'
    script=$dir/restore-rows.sh
    {
        printf '#!/usr/bin/env bash\n# Puts the server_modules and server_extensions rows that update.sh changed back as they were (rows.tsv). Run as root with the service stopped.\n'
        printf 'set -euo pipefail\n'
        printf 'exec runuser -u postgres -- psql -X -q -v ON_ERROR_STOP=1 -d %q' "$CONTROL_DB"
        while IFS= read -r -d '' arg; do printf ' -v %q' "$arg"; done < <(bms_package_restore_args "$dir/rows.tsv")
        printf ' < %q\n' "$dir/restore-rows.sql"
    } > "$script" || die 'No se pudo preparar el script de vuelta atras de las filas.'
    chmod 700 "$script"
    # Parsed once here: a script that does not even parse must not be found out during a rollback.
    bash -n "$script" || die 'El script de vuelta atras de las filas no es valido.'
}

# Step 4b (STAGE=swapped): the jars, then the rows in ONE transaction. A failure from the first jar on is rolled back by
# rollback_packages (PACKAGES_CHANGED).
install_packages() {
    local validated=$PACKAGE_WORK_DIR/validated.json count i kind id name folder dir sha actual args_file vars=() item sql tmp
    (( PACKAGE_COUNT > 0 )) || return 0
    # The mark goes after the wait: when the wait fails nothing was touched and the rollback has nothing of the packages to undo (B1).
    stop_service_user_processes 10 || die "Siguen corriendo procesos de $SERVICE_USER y no se pudieron matar: no se instalan los paquetes en sus carpetas (podrian haber puesto enlaces)."
    PACKAGES_CHANGED=true
    count=$(jq 'length' "$validated") || die 'validated.json de paquetes ilegible.'
    (( count == PACKAGE_COUNT )) || die 'El numero de paquetes recompilados no coincide con el plan.'
    for ((i = 0; i < count; i++)); do
        kind=$(jq -r ".[$i].kind" "$validated")
        id=$(jq -r ".[$i].id" "$validated")
        name=$(jq -r ".[$i].jarName" "$validated")
        sha=$(jq -r ".[$i].sha256" "$validated")
        bms_package_jar_name_ok "$kind" "$id" "$(jq -r ".[$i].new" "$validated")" "$name" || die 'Entrada de paquete no valida (no deberia pasar: ya se valido).'
        folder=server-modules
        [[ $kind == module ]] || folder=server-extensions
        dir=$APP_DIR/$folder/$id
        # Real directories only: the service user owns them and could have put a link where root is about to write.
        [[ -d $dir && ! -L $dir && $(realpath -e -- "$dir") == "$dir" ]] || die "$dir no es un directorio normal; no se instala el paquete $kind/$id."
        [[ ! -e $dir/$name && ! -L $dir/$name || -f $dir/$name && ! -L $dir/$name ]] || die "$dir/$name no es un archivo normal; no se instala el paquete $kind/$id."
        actual=$(sha256sum -- "$PACKAGE_WORK_DIR/jars/$kind-$id.jar" | awk '{ print $1 }')
        [[ $actual == "$sha" ]] || die "El jar de $kind/$id cambio despues de comprobarlo."
        # The copy is made under a new name (mktemp creates it, no link is followed) and takes its place with one rename: a
        # half-written jar is never where the server looks for it, and a link in the final name is replaced, not followed.
        tmp=$(mktemp -p "$dir" ".update-new.XXXXXX") || die "No se pudo preparar el jar de $kind/$id en $dir."
        if ! install -o "$SERVICE_USER" -g "$SERVICE_USER" -m 600 -- "$PACKAGE_WORK_DIR/jars/$kind-$id.jar" "$tmp" ||
            [[ ! -f $tmp || -L $tmp || $(sha256sum -- "$tmp" | awk '{ print $1 }') != "$sha" ]] ||
            ! mv -T -- "$tmp" "$dir/$name"; then
            rm -f -- "$tmp"
            die "No se pudo instalar el jar de $kind/$id."
        fi
    done
    args_file=$(mktemp -p "$PACKAGE_WORK_DIR" args.XXXXXX)
    bms_package_register_args "$PACKAGE_MODE" "$validated" "$PACKAGE_WORK_DIR/plan.json" "$APP_DIR" "$BUILD_SHA" > "$args_file" || die 'No se pudieron preparar los valores del registro de paquetes.'
    while IFS= read -r -d '' item; do vars+=(-v "$item"); done < "$args_file"
    sql=$(bms_package_register_sql "$PACKAGE_MODE" "$validated") || die 'No se pudo preparar el registro de paquetes.'
    bms_pg_exec "$CONTROL_DB" ${vars[@]+"${vars[@]}"} <<< "$sql" ||
        die 'No se pudo registrar los paquetes recompilados (una fila no coincidio o PostgreSQL fallo); no se cambio ninguna fila.'
    printf 'Paquetes instalados y registrados: %s.\n' "$count"
}

# What the owner does by hand when the new release is judged bad AFTER STAGE=done (nothing is automatic then: CRM_EXTENSION_API.md,
# "Vuelta atras"). Printed by the rollback when it could not finish, and kept in README form next to the backup.
# shellcheck disable=SC2329 # called from the EXIT trap
restore_packages_help() {
    [[ -n $BACKUP_DIR && -d $BACKUP_DIR/packages ]] || return 0
    printf '\nPaquetes: copia previa a la actualizacion en %s/packages (carpetas) y %s/packages/rows.tsv (filas).\n' "$BACKUP_DIR" "$BACKUP_DIR" >&2
    printf 'Para volver a los paquetes anteriores a mano, con el servicio detenido (sudo systemctl stop bms):\n' >&2
    printf '  sudo rm -rf %s/server-modules %s/server-extensions\n' "$APP_DIR" "$APP_DIR" >&2
    printf '  sudo cp -a %s/packages/server-modules %s/packages/server-extensions %s/\n' "$BACKUP_DIR" "$BACKUP_DIR" "$APP_DIR" >&2
    printf '  sudo bash %s/packages/restore-rows.sh\n' "$BACKUP_DIR" >&2
    printf '  (restore-rows.sh vuelve a dejar las filas de server_modules y server_extensions como estaban;\n' >&2
    printf '   para volver a la version anterior completa restaura tambien app/ y web/ de %s y arranca: sudo systemctl start bms)\n' "$BACKUP_DIR" >&2
}

# Whether the jar of every row saved in [rows] (rows.tsv) is on disk with the sha256 its row says (a module: package_sha256; an
# extension: jarSha256 of its manifest). Prints "kind/id (reason)" for each package that is not, one per line. A row without a
# hash to compare is not listed (nothing to check). Status 1 when something was printed.
# shellcheck disable=SC2329 # called from rollback_packages, which the EXIT trap calls
rollback_packages_verify() {
    local rows=$1 kind id version a b c d e f g h path expected actual manifest bad=0
    while IFS=$'\t' read -r kind id version a b c d e f g h; do
        [[ -n $kind ]] || continue
        expected=$BMS_NULL
        case $kind in
            module) path=$c expected=$b ;;
            extension)
                path=$f
                manifest=$(printf '%s' "$g" | base64 -d 2>/dev/null) || manifest=''
                expected=$(jq -r '.jarSha256 // "{null}"' <<< "$manifest" 2>/dev/null) || expected=$BMS_NULL ;;
            *) continue ;;
        esac
        if [[ -z $path || ! -f $path || -L $path ]]; then printf '%s/%s (falta el jar %s)\n' "$kind" "$id" "${path##*/}"; bad=1; continue; fi
        if [[ $expected == "$BMS_NULL" ]] || ! valid_sha256 "$expected"; then continue; fi
        actual=$(sha256sum -- "$path" | awk '{ print $1 }')
        if [[ $actual != "$expected" ]]; then printf '%s/%s (el jar %s no es el de su fila)\n' "$kind" "$id" "${path##*/}"; bad=1; fi
    done < "$rows"
    (( bad == 0 ))
}

# Rollback of the packages (part of rollback_after_failure): the folder of each package the plan names comes back from the
# backup, then the rows from rows.tsv by restore-rows.sh. These are the rows the update itself changed, not the databases.
# The service user must have no process (the folders are its own and could hold links); each folder is copied under a new
# name, only if the disk has room for it, and takes its place with renames. At the end the jar of every package is checked
# against its row, and the packages left inconsistent (a new jar with an old row, old jars with new rows) are listed by name.
# Returns 1 when something could not be restored (it still tries everything).
# shellcheck disable=SC2329 # called from the EXIT trap
rollback_packages() {
    local code=0 kind id version folder root src dst need avail failed=() rows_ok=false rows=$BACKUP_DIR/packages/rows.tsv line
    [[ $PACKAGES_CHANGED == true && -n $BACKUP_DIR && -f $PACKAGE_WORK_DIR/plan.json ]] || return 0
    printf 'Se restauran los paquetes instalados y sus filas (server_modules, server_extensions)...\n' >&2
    # The service is stopped here: what the service user still runs is killed first, and only then is the restore refused (M1).
    if ! stop_service_user_processes 15; then
        printf 'ERROR: siguen corriendo procesos de %s y no se pudieron matar: no se tocan sus carpetas de paquetes (podrian haber puesto enlaces). Con el servicio parado y sin procesos, restauralos a mano.\n' "$SERVICE_USER" >&2
        restore_packages_help
        return 1
    fi
    while IFS=$'\t' read -r kind id version; do
        [[ -n $kind ]] || continue
        # What is removed below comes from the plan: nothing is touched for an id that is not one (an empty id would be the whole root).
        valid_package_id "$id" || { printf 'ERROR: el plan trae un id de paquete no valido: no se restaura esa entrada.\n' >&2; code=1; continue; }
        case $kind in module) folder=server-modules ;; extension) folder=server-extensions ;; *) code=1; continue ;; esac
        root=$APP_DIR/$folder
        src=$BACKUP_DIR/packages/$folder/$id
        dst=$root/$id
        if [[ $dst == "$root" || $dst != "$root/"?* || $dst == *..* ]]; then
            printf 'ERROR: la ruta %s no es la de un paquete: no se restaura.\n' "$dst" >&2; code=1; failed+=("$kind/$id (ruta no valida)"); continue
        fi
        if [[ ! -d $src ]]; then
            printf 'AVISO: el respaldo no tiene %s: se deja %s como esta.\n' "$src" "$dst" >&2
            continue
        fi
        if [[ ! -d $root || -L $root ]]; then
            printf 'ERROR: %s no es un directorio normal: no se restaura %s.\n' "$root" "$dst" >&2; code=1; failed+=("$kind/$id (carpeta raiz no normal)"); continue
        fi
        need=$(du -sk -- "$src" 2>/dev/null | awk '{ print $1 }')
        avail=$(df -Pk -- "$root" 2>/dev/null | awk 'NR == 2 { print $4 }')
        if ! bms_ascii_match "$need" '^[0-9]+$' || ! bms_ascii_match "$avail" '^[0-9]+$' || (( avail < need + 1024 )); then
            printf 'ERROR: no hay espacio para copiar %s a %s (hacen falta %s KiB y hay %s): no se restaura.\n' "$src" "$root" "${need:-?}" "${avail:-?}" >&2
            code=1; failed+=("$kind/$id (sin espacio)"); continue
        fi
        rm -rf --one-file-system -- "$dst.rollback" "$dst.replaced"
        if ! cp -a -- "$src" "$dst.rollback"; then
            printf 'ERROR: no se pudo copiar %s a %s.rollback (disco lleno?); %s queda como estaba.\n' "$src" "$dst" "$dst" >&2
            rm -rf --one-file-system -- "$dst.rollback"
            code=1; failed+=("$kind/$id (copia fallida)"); continue
        fi
        if [[ -e $dst || -L $dst ]] && ! mv -T -- "$dst" "$dst.replaced"; then
            printf 'ERROR: no se pudo apartar %s.\n' "$dst" >&2
            rm -rf --one-file-system -- "$dst.rollback"
            code=1; failed+=("$kind/$id (no se aparto la carpeta)"); continue
        fi
        if mv -T -- "$dst.rollback" "$dst"; then
            rm -rf --one-file-system -- "$dst.replaced"
            printf 'Paquete %s/%s restaurado.\n' "$kind" "$id" >&2
        else
            printf 'ERROR: no se pudo restaurar %s desde %s.\n' "$dst" "$src" >&2
            [[ ! -e $dst.replaced ]] || mv -T -- "$dst.replaced" "$dst"
            rm -rf --one-file-system -- "$dst.rollback"
            code=1; failed+=("$kind/$id (no se pudo colocar la copia)")
        fi
    done < <(bms_package_plan_items "$PACKAGE_WORK_DIR/plan.json")
    if [[ -x $BACKUP_DIR/packages/restore-rows.sh ]]; then
        if bash "$BACKUP_DIR/packages/restore-rows.sh" >/dev/null; then
            printf 'Filas de server_modules y server_extensions restauradas.\n' >&2
            rows_ok=true
        else
            printf 'ERROR: no se pudieron restaurar las filas de paquetes (%s/packages/rows.tsv).\n' "$BACKUP_DIR" >&2
            code=1
        fi
    else
        printf 'AVISO: no hay %s/packages/restore-rows.sh: las filas no se habian cambiado todavia.\n' "$BACKUP_DIR" >&2
        rows_ok=true
    fi
    # What is left: every jar against its row. A package whose folder or rows could not be restored is named whatever the check says.
    if [[ -f $rows ]]; then
        while IFS= read -r line; do
            code=1
            # A package already listed for another reason is listed once.
            [[ ${failed[*]-} != *"${line%% *} ("* ]] || continue
            failed+=("$line")
        done < <(rollback_packages_verify "$rows")
    fi
    if [[ $rows_ok != true ]]; then failed+=('las filas de server_modules y server_extensions siguen con los valores nuevos'); fi
    if (( ${#failed[@]} > 0 )); then
        printf 'PAQUETES INCOHERENTES tras la vuelta atras (jar y fila no coinciden o no se pudo restaurar):\n' >&2
        printf '  - %s\n' "${failed[@]}" >&2
    fi
    (( code == 0 )) || restore_packages_help
    return "$code"
}
# END packages-system

# BEGIN smoke (scripts/ubuntu/tests/smoke_compare_test.sh runs these on files; they need jq and the validators block)
# The smoke check after a deployment (CRM_EXTENSION_API.md C0.12): the server writes package-health.json when it has started
# (the number of MCP tools of each module, the status of each module and extension: ids, versions, counts and statuses, never
# text of companies, customers or messages); update.sh keeps the file of the previous deployment and compares. The result is
# INFORMATION: a suspicious one never rolls anything back (the owner decides) and never changes the exit code.

# The health file [file] from the service user's folder as a root copy in [dest]: a regular file, not a link, at most 1 MiB, valid
# JSON of the expected shape. Fails otherwise.
bms_smoke_read_health() {
    local file=$1 dest=$2
    [[ -f $file && ! -L $file ]] || return 1
    [[ $(stat -c %s -- "$file") -le 1048576 ]] || return 1
    # Read without following a link or waiting on a FIFO put there after the checks above (the service user owns the folder).
    bms_safe_copy "$file" "$dest" 1048576 || return 1
    jq -e 'type == "object" and (.core | type) == "string" and (.modules | type) == "array" and (.extensions | type) == "array"' "$dest" > /dev/null 2>&1
}

# Waits until the service wrote a health file for THIS start: core = [core] and generatedAt not before [started] (epoch seconds).
# The copy that passed goes to [dest]. Arguments: file core started timeout-seconds interval-seconds dest. Status 1 on timeout.
# The file may say how far the server got with an optional "phase": "linked" (the extensions are linked, the schema check still runs)
# or "schemas" (the schema check is done; the last write of the start). A file without "phase" is final at once (a server that does not
# write it); with "phase" = "linked" the wait goes on for "schemas" until the deadline. If that never comes, the "linked" copy is what
# [dest] holds, the function returns 0 and BMS_SMOKE_SCHEMAS_PENDING is "yes" (the caller says the schema check was not finished).
BMS_SMOKE_SCHEMAS_PENDING=no
bms_smoke_wait() {
    local file=$1 core=$2 started=$3 timeout=$4 interval=$5 dest=$6 deadline phase linked=no
    deadline=$((SECONDS + timeout))
    BMS_SMOKE_SCHEMAS_PENDING=no
    while :; do
        if bms_smoke_read_health "$file" "$dest" &&
            jq -e --arg core "$core" --argjson since "$started" \
                '.core == $core and ((.generatedAt | type) == "string") and ((.generatedAt | sub("\\.[0-9]+"; "") | sub("[+-]00:?00$"; "Z") | fromdateiso8601) >= $since)' "$dest" > /dev/null 2>&1; then
            phase=$(jq -r 'if has("phase") then (.phase | if type == "string" then . else "{invalid}" end) else "{none}" end' "$dest" 2>/dev/null) || phase='{invalid}'
            if [[ $phase != linked ]]; then return 0; fi
            # Only the extensions' linking is in it so far: keep this copy and wait for the schema check.
            cp -- "$dest" "$dest.linked" 2>/dev/null && linked=yes
        fi
        if (( SECONDS >= deadline )); then
            if [[ $linked == yes && -f $dest.linked ]] && mv -f -- "$dest.linked" "$dest"; then
                BMS_SMOKE_SCHEMAS_PENDING=yes
                return 0
            fi
            return 1
        fi
        sleep "$interval"
    done
}

# The comparison of two health files: [before] (the file of the previous deployment, or a path that does not exist) and [after].
# One line each, starting with its level: SOSPECHOSO (a module that had MCP tools has none now, or is missing; any module or
# extension whose status is not ok; a file or value that is not what the server writes), WARN (fewer tools than before, the
# modules listed), INFO (no baseline), PASS (nothing to report). Prints ids, numbers and statuses only. The status is 1 when
# any line is SOSPECHOSO. It never prints the problems text of the file.
bms_smoke_compare() {
    local before=$1 after=$2 line id tools status old suspicious=0 warned=0 baseline=yes
    local -A before_tools=() after_tools=()
    if ! jq -e 'type == "object" and (.modules | type) == "array" and (.extensions | type) == "array"' "$after" > /dev/null 2>&1; then
        printf 'SOSPECHOSO package-health.json no tiene el formato que escribe el servidor\n'
        return 1
    fi
    # The optional "phase" is "linked" or "schemas"; anything else is not what the server writes.
    if ! jq -e '(has("phase") | not) or (.phase == "linked" or .phase == "schemas")' "$after" > /dev/null 2>&1; then
        printf 'SOSPECHOSO el campo phase de package-health.json no es linked ni schemas\n'
        suspicious=1
    fi
    if [[ ! -f $before ]] || ! jq -e 'type == "object" and (.modules | type) == "array"' "$before" > /dev/null 2>&1; then
        baseline=no
    fi
    if [[ $baseline == yes ]]; then
        while IFS=$'\t' read -r id tools; do
            valid_package_id "$id" || continue
            bms_ascii_match "$tools" '^(0|[1-9][0-9]{0,8})$' || continue
            before_tools[$id]=$tools
        done < <(jq -r 'def v: if . == null or . == "" then "{null}" else tostring end; .modules[] | [(.id | v), (.mcpTools | v)] | @tsv' "$before" 2> /dev/null)
    fi
    while IFS=$'\t' read -r id tools status; do
        if ! valid_package_id "$id"; then
            printf 'SOSPECHOSO hay un modulo con un id no valido en el archivo de salud\n'; suspicious=1; continue
        fi
        # A plain decimal number: "08" would be an invalid octal for (( )), which then reads as false and hides the loss.
        if ! bms_ascii_match "$tools" '^(0|[1-9][0-9]{0,8})$'; then
            printf 'SOSPECHOSO modulo %s: el numero de herramientas MCP no es un numero\n' "$id"; suspicious=1; continue
        fi
        after_tools[$id]=$tools
        if ! bms_ascii_match "$status" '^[a-z_]{1,32}$'; then
            printf 'SOSPECHOSO modulo %s: estado no valido\n' "$id"; suspicious=1
        elif [[ $status != ok ]]; then
            printf 'SOSPECHOSO modulo %s: estado %s (no ok)\n' "$id" "$status"; suspicious=1
        fi
        if [[ $baseline == yes && -n ${before_tools[$id]+x} ]]; then
            old=${before_tools[$id]}
            if (( old > 0 && tools == 0 )); then
                printf 'SOSPECHOSO modulo %s: %s herramientas MCP antes y 0 ahora\n' "$id" "$old"; suspicious=1
            elif (( tools < old )); then
                printf 'WARN modulo %s: %s herramientas MCP antes y %s ahora\n' "$id" "$old" "$tools"; warned=1
            fi
        fi
    done < <(jq -r 'def v: if . == null or . == "" then "{null}" else tostring end; .modules[] | [(.id | v), (.mcpTools | v), (.status | v)] | @tsv' "$after" 2> /dev/null)
    if [[ $baseline == yes ]]; then
        for id in "${!before_tools[@]}"; do
            [[ -z ${after_tools[$id]+x} ]] || continue
            if (( before_tools[$id] > 0 )); then
                printf 'SOSPECHOSO modulo %s: %s herramientas MCP antes y ya no figura\n' "$id" "${before_tools[$id]}"; suspicious=1
            fi
        done
    fi
    while IFS=$'\t' read -r id status; do
        if ! valid_package_id "$id"; then
            printf 'SOSPECHOSO hay una extension con un id no valido en el archivo de salud\n'; suspicious=1; continue
        fi
        if ! bms_ascii_match "$status" '^[a-z_]{1,32}$'; then
            printf 'SOSPECHOSO extension %s: estado no valido\n' "$id"; suspicious=1
        elif [[ $status != ok ]]; then
            printf 'SOSPECHOSO extension %s: estado %s (no ok)\n' "$id" "$status"; suspicious=1
        fi
    done < <(jq -r 'def v: if . == null or . == "" then "{null}" else tostring end; .extensions[] | [(.id | v), (.status | v)] | @tsv' "$after" 2> /dev/null)
    if [[ $baseline == no ]]; then
        printf 'INFO sin linea base (no hay archivo de salud del despliegue anterior): se anota este como base\n'
    elif (( suspicious == 0 && warned == 0 )); then
        printf 'PASS ningun modulo perdio herramientas MCP y todos los estados son ok\n'
    fi
    (( suspicious == 0 ))
}

# The whole check: waits for the new health file, compares it with [before], and writes the result (also printed) to [out]
# (root-only, replaced atomically). The first line is "Resultado: SOSPECHOSO|WARN|INFO|PASS". Always returns 0: after
# STAGE=done nothing can fail the update. Arguments: health-file before-file core started timeout interval out commit
bms_smoke_run() {
    local health=$1 before=$2 core=$3 started=$4 timeout=$5 interval=$6 out=$7 commit=$8 work lines verdict compare_status=0 tmp
    work=$(mktemp -d) || return 0
    tmp=$work/result
    if ! bms_smoke_wait "$health" "$core" "$started" "$timeout" "$interval" "$work/after.json"; then
        lines="WARN no aparecio un package-health.json nuevo (core $core) en $timeout s: no se pudo comparar"
        verdict=WARN
    else
        lines=$(bms_smoke_compare "$before" "$work/after.json") || compare_status=$?
        if [[ $BMS_SMOKE_SCHEMAS_PENDING == yes ]]; then
            # What is compared is the file of the linking phase: no PASS can be given before the schema check has finished.
            lines="WARN la comprobacion de esquemas no habia terminado a los $timeout s (el archivo esta en la fase linked): se compara lo que habia
$(grep -v '^PASS ' <<< "$lines" || true)"
        fi
        if (( compare_status != 0 )); then verdict=SOSPECHOSO
        elif grep -q '^WARN ' <<< "$lines"; then verdict=WARN
        elif grep -q '^INFO ' <<< "$lines"; then verdict=INFO
        else verdict=PASS; fi
    fi
    {
        printf 'Resultado: %s\n' "$verdict"
        printf 'Fecha: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        printf 'Core: %s\n' "$core"
        printf 'Commit: %s\n' "$commit"
        printf '%s\n' "$lines"
    } > "$tmp"
    cat -- "$tmp"
    ( umask 077; install -d -m 700 -- "$(dirname -- "$out")" && cp -- "$tmp" "$out.tmp" && chmod 600 "$out.tmp" && mv -f -- "$out.tmp" "$out" ) ||
        printf 'AVISO: no se pudo guardar %s\n' "$out" >&2
    rm -rf --one-file-system -- "$work"
    SMOKE_VERDICT=$verdict
    return 0
}
# END smoke

# Tools the update needs from the backup on (pg_dump, openssl...): checked before the build, so a missing one never
# stops the update after the service is stopped.
require_tools() {
    local tool missing=()
    for tool in awk sed find sort mktemp realpath install stat cmp runuser git tar sha256sum curl openssl psql pg_dump \
        systemctl systemd-analyze journalctl flock; do
        command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
    done
    (( ${#missing[@]} == 0 )) || die "Faltan herramientas: ${missing[*]} (instala sus paquetes, p. ej. openssl, postgresql-client, curl). No se cambio nada."
}

# Tools the packages' recompilation needs (jq builds plan.json and reads result.json): checked in step 0, before anything changes.
require_package_tools() {
    local tool missing=()
    for tool in jq base64 tr cut head cp sha256sum sed grep find dd timeout pgrep pkill du stat; do
        command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
    done
    (( ${#missing[@]} == 0 )) || die "Faltan herramientas para recompilar los paquetes: ${missing[*]} (instala sus paquetes: sudo apt-get install jq). No se cambio nada."
}

# Everything server.env must hold after configure_server_env, generated and validated before the build (nothing is
# written here): the provisioning login and its password, the master key, DB_URL's shape. A failure stops the update
# with the server untouched and running; configure_server_env (after the stop) only writes these values.
PLANNED_PROVISIONER=''
PLANNED_PROVISIONER_PASSWORD=''
PLANNED_MASTER_KEY=''
plan_update_config() {
    local db_url password
    db_url=$(config_value DB_URL)
    [[ -n $db_url ]] || die 'DB_URL no existe en /etc/bms/server.env. No se cambio nada.'
    tenant_prefix_of "$db_url" >/dev/null || die 'No se pudo inferir TENANT_JDBC_URL_PREFIX desde DB_URL. No se cambio nada.'
    db_host_port "$db_url" >/dev/null || die 'No se pudo leer servidor y puerto de DB_URL. No se cambio nada.'
    resolve_provisioner_role
    valid_role_name "$PLANNED_PROVISIONER" || die 'DB_PROVISIONING_USER invalido en server.env. No se cambio nada.'
    [[ $PLANNED_PROVISIONER != "$DB_USER" ]] || die 'DB_PROVISIONING_USER debe ser distinto de DB_USER. No se cambio nada.'
    if config_has_key DB_PROVISIONING_PASSWORD; then
        password=$(config_value DB_PROVISIONING_PASSWORD)
        password=${password#\"}
        password=${password%\"}
        valid_provisioner_password "$password" ||
            die 'DB_PROVISIONING_PASSWORD de server.env debe tener al menos 16 caracteres ASCII imprimibles, sin ":" ni "\". No se cambio nada.'
        PLANNED_PROVISIONER_PASSWORD=$(config_value DB_PROVISIONING_PASSWORD)
    else
        PLANNED_PROVISIONER_PASSWORD=$(generate_provisioner_password) || die 'openssl no genero la contrasena de aprovisionamiento. No se cambio nada.'
        valid_provisioner_password "$PLANNED_PROVISIONER_PASSWORD" ||
            die 'La contrasena de aprovisionamiento generada no paso la validacion (revisa: sudo bash update.sh --self-test). No se cambio nada.'
    fi
    unset password
    if ! config_has_key BMS_MASTER_KEY; then
        PLANNED_MASTER_KEY=$(openssl rand -base64 32) && [[ -n $PLANNED_MASTER_KEY ]] || die 'openssl no genero BMS_MASTER_KEY. No se cambio nada.'
    fi
}

# 2b. Outbound mail of the server itself (mail-relay.sh; SELF_HOSTING.md "Outbound mail"). Optional: it never stops the update and
# never rolls back; a failure only warns. MAIL_APPLY_RESULT: ready (apply ended 0), disabled (the owner ran bms-mail disable),
# skipped (SMTP_HOST is set: the external SMTP has priority, or this is a rehearsal or a web-only update), owner_off
# (server.env says MAIL_LOCAL_ENABLED=false: the owner's choice, nothing is applied; only bms-mail enable turns it on again) or failed.
MAIL_APPLY_RESULT=skipped
prepare_local_mail() {
    local status=0
    MAIL_APPLY_RESULT=skipped
    [[ $REHEARSE != true ]] || return 0
    if [[ -n $(config_value SMTP_HOST) ]]; then
        printf 'Correo propio: SMTP_HOST tiene valor (SMTP externo con prioridad); no se prepara Postfix.\n'
        return 0
    fi
    if [[ $(config_value MAIL_LOCAL_ENABLED) == false ]]; then
        MAIL_APPLY_RESULT=owner_off
        printf 'Correo propio: server.env dice MAIL_LOCAL_ENABLED=false; se respeta y no se prepara. sudo bms-mail enable lo activa.\n'
        return 0
    fi
    if [[ ! -f $TRUSTED_DIR/scripts/ubuntu/mail-relay.sh ]]; then
        warn 'esta referencia no trae scripts/ubuntu/mail-relay.sh; el correo propio no se prepara.'
        return 0
    fi
    printf 'Preparando el correo propio del servidor (Postfix en loopback + OpenDKIM)...\n'
    # "|| status=$?": an optional step must not trip set -e or the ERR trap.
    bash "$TRUSTED_DIR/scripts/ubuntu/mail-relay.sh" apply || status=$?
    case "$status" in
        0) MAIL_APPLY_RESULT=ready ;;
        3)
            MAIL_APPLY_RESULT=disabled
            printf 'Correo propio: desactivado por el dueño (bms-mail disable); se deja asi. sudo bms-mail enable lo activa.\n'
            ;;
        *)
            MAIL_APPLY_RESULT=failed
            warn "no se pudo preparar el correo propio (codigo $status); la actualizacion sigue. Reintenta despues: sudo bms-mail enable."
            ;;
    esac
    return 0
}

# MAIL_LOCAL_* of server.env from what prepare_local_mail found: true only when apply ended well and SMTP_HOST is empty; a failure
# keeps what the file already says (a transient failure must not switch a working mail off, and writes nothing when the key is
# absent so that a later update can still turn it on). An explicit false is never overwritten here (only bms-mail enable does).
configure_local_mail_env() {
    local domain
    case "$MAIL_APPLY_RESULT" in
        ready) set_config_value MAIL_LOCAL_ENABLED true ;;
        disabled) set_config_value MAIL_LOCAL_ENABLED false ;;
        *) ;;
    esac
    domain=$(config_value BMS_PUBLIC_BASE_URL)
    domain=${domain#*://}
    domain=${domain%%/*}
    if bms_ascii_match "$domain" '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$' && (( ${#domain} <= 240 )); then
        append_config_value MAIL_LOCAL_FROM "no-reply@$domain"
    fi
    append_config_value MAIL_LOCAL_IPV6 false
    append_config_value MAIL_LOCAL_TLS may
    return 0
}

configure_server_env() {
    local db_url tenant_prefix
    install -d -m 755 "$APP_DIR/company-backups"
    chown bms:bms "$APP_DIR/company-backups"
    chmod 700 "$APP_DIR/company-backups"
    install -d -m 700 "$APP_DIR/server-modules"
    chown bms:bms "$APP_DIR/server-modules"
    # El servidor guarda los paquetes de extension en la carpeta hermana de server-modules.
    install -d -m 700 "$APP_DIR/server-extensions"
    chown bms:bms "$APP_DIR/server-extensions"
    install -d -m 700 "$APP_DIR/company-files"
    chown bms:bms "$APP_DIR/company-files"

    db_url=$(config_value DB_URL)
    tenant_prefix=$(tenant_prefix_of "$db_url") || die 'No se pudo inferir TENANT_JDBC_URL_PREFIX desde DB_URL.'

    # Copia de server.env antes de tocarla: solo root, se conservan las ultimas tres.
    install -m 600 -o root -g root "$CONFIG_FILE" "$CONFIG_FILE.update-backup.$(date -u +%Y%m%dT%H%M%SZ)"
    append_config_value TENANT_DATABASES_JSON '[]'
    append_config_value TENANT_JDBC_URL_PREFIX "$tenant_prefix"
    # M5: the server reads the company migrations from a root-owned copy shipped with the release, never from
    # /opt/bms/source (which the service user can write, and whose SQL would later run as the owner's role).
    set_config_value MIGRATIONS_ROOT "$APP_RUNTIME_DIR/migrations"
    append_config_value COMPANY_BACKUPS_ROOT "$APP_DIR/company-backups"
    append_config_value COMPANY_FILES_ROOT "$APP_DIR/company-files"
    append_config_value MODULE_CATALOG_URL 'https://github.com/alexcalbri/BMS/tree/master/modules'
    append_config_value MODULE_PACKAGES_ROOT "$APP_DIR/server-modules"
    append_config_value MODULE_GITHUB_TOKEN ''
    # Instalar extensiones desde un ZIP o una URL queda apagado por seguridad; pon true y reinicia bms para activarlo.
    append_config_value EXTENSION_UPLOAD_ENABLED false
    append_config_value VERSION_CATALOG_URL ''
    # Llave maestra de los secretos cifrados: se genera una sola vez y nunca se regenera.
    if ! config_has_key BMS_MASTER_KEY; then
        append_config_value BMS_MASTER_KEY "$PLANNED_MASTER_KEY"
        printf 'Respalda BMS_MASTER_KEY (%s) fuera del servidor: sin ella no se pueden leer los secretos guardados (SELF_HOSTING.md, seccion 14).\n' "$CONFIG_FILE"
    fi
    append_config_value CORE_UPDATE_REF master
    if [[ -f $NGINX_SITE ]] && grep -Eq 'listen[[:space:]]+443' "$NGINX_SITE"; then
        append_config_value PUBLIC_SCHEME https
    else
        append_config_value PUBLIC_SCHEME http
    fi
    # Base publica fija de los enlaces en correos (cancelar la recuperacion por correo, TWO_FACTOR.md) y de los metadatos
    # OAuth de agentes; evita confiar en la cabecera Host del cliente. Se toma del sitio de Nginx de BMS (dominio validado).
    if [[ -f $NGINX_SITE ]] && ! config_has_key BMS_PUBLIC_BASE_URL; then
        local site_scheme site_domain
        if read -r site_scheme site_domain _ < <(bms_nginx_site_params "$NGINX_SITE"); then
            append_config_value BMS_PUBLIC_BASE_URL "${site_scheme}://${site_domain}"
        else
            warn "no se pudo leer el dominio de $NGINX_SITE; BMS_PUBLIC_BASE_URL queda sin definir (los enlaces usan el Host validado)."
        fi
    fi
    append_config_value ACME_EMAIL ''
    append_config_value SMTP_HOST ''
    append_config_value SMTP_PORT 587
    append_config_value SMTP_USERNAME ''
    append_config_value SMTP_PASSWORD ''
    append_config_value SMTP_FROM ''
    append_config_value SMTP_SECURITY starttls
    configure_local_mail_env
    # Login propio del aprovisionamiento de empresas (SELF_HOSTING.md, Roles de PostgreSQL): los valores ya se generaron y
    # validaron en plan_update_config, antes de compilar y de detener el servicio.
    append_config_value DB_PROVISIONING_USER "$PLANNED_PROVISIONER"
    append_config_value DB_PROVISIONING_PASSWORD "$PLANNED_PROVISIONER_PASSWORD"
    chown root:root "$CONFIG_FILE"
    chmod 600 "$CONFIG_FILE"
    local backup
    for backup in "$CONFIG_FILE".update-backup.*; do
        [[ -f $backup && ! -L $backup ]] && chmod 600 -- "$backup"
    done
    prune_old /etc/bms 'server.env.update-backup.*' "$KEEP_ENV_BACKUPS"
}

# The unit uses ProtectSystem=strict; backups, company files and module packages need write access.
configure_service_writable_paths() {
    local dropin_dir=/etc/systemd/system/$SERVICE_NAME.d
    local dropin=$dropin_dir/writable-paths.conf
    local expected
    expected=$(printf '[Service]\nReadWritePaths=%s %s %s %s\n' "$APP_DIR/company-backups" "$APP_DIR/company-files" "$APP_DIR/server-modules" "$APP_DIR/server-extensions")
    if [[ -f $dropin && $(cat "$dropin") == "$expected" ]]; then
        return
    fi
    install -d -m 755 "$dropin_dir"
    printf '%s\n' "$expected" > "$dropin"
    chmod 644 "$dropin"
    printf 'Servicio actualizado con rutas escribibles para backups y modulos.\n'
}

# A6: sandbox of bms.service as a drop-in (scripts/ubuntu/units.sh). The previous drop-in directory is kept in the
# update's backup so a failed start can take it back.
configure_service_hardening() {
    local filter memory
    filter=$(config_value BMS_SYSCALL_FILTER)
    memory=$(bms_default_memory_max "$(config_value BMS_MEMORY_MAX)")
    if [[ $(bms_service_hardening "${filter:-false}" "$memory" | bms_write_dropin "$SERVICE_NAME") == changed ]]; then
        printf 'Servicio endurecido (%s.d/hardening.conf).\n' "$SERVICE_NAME"
    fi
    systemd-analyze verify "/etc/systemd/system/$SERVICE_NAME" >/dev/null 2>&1 ||
        warn "systemd-analyze verify da avisos para $SERVICE_NAME; revisa: systemd-analyze verify /etc/systemd/system/$SERVICE_NAME"
}

# The transport db-roles.sh needs (its one rule about psql output is in the header of db-roles.sh): psql as the
# PostgreSQL superuser connected to [database], SQL on stdin. It adds nothing about output; bms_pg_query and
# bms_pg_exec add -q, -X and ON_ERROR_STOP in one place.
bms_pg_transport() {
    local database=$1
    shift
    runuser -u postgres -- psql -d "$database" "$@"
}

# The same as the provisioning login over TCP with the root-only passfile (db-roles.sh verifies access with it).
bms_pg_as_provisioner() {
    local database=$1
    shift
    PGPASSFILE=$PROVISIONER_PASSFILE PGCONNECT_TIMEOUT=15 psql -w \
        -h "$MIGRATION_HOST" -p "$MIGRATION_PORT" -U "$PROVISIONER" -d "$database" "$@"
}

# Free space for everything the update writes, each need on the file system where it lands (bms_space_needs_ok):
#   BACKUP_ROOT    the pg_dump copy of every database (BMS_UPDATE_SKIP_DB_DUMP=true skips it) and the copy of the installed distribution;
#   ROOT_STATE_DIR the temporary swap file the update still has to create (ensure_update_swap runs after the first check; once it
#                  exists it is no longer missing and adds nothing) and the tar copy_dist_as_bms makes on the way, before the freeze;
#   APP_DIR        the frozen copy of the distribution (A1) and the copy step 4 assembles next to the installed one (just the second
#                  one once the frozen copy exists).
# The size of the distribution is the installed one's (the new one is about the same; the 2 GiB of margin covers the difference).
# Memory is the swap rule: 2 x RAM is part of the sum above, and the CLI (-Xmx512m, plus its compiler's 768 MiB) only runs after Gradle
# and every process of the build user are gone, so it fits in the 3.9 GB of the VPS with that swap. Measured apart, the copy fit, the
# swap took the room and the second check failed 15 to 40 minutes later.
check_update_space() {
    local db_bytes=0 swap_bytes=0 swap_kb decision action mib app_kb dist_bytes tar_bytes=0 app_bytes
    if [[ ${BMS_UPDATE_SKIP_DB_DUMP:-} != true ]]; then
        DB_BYTES=$(bms_backup_size "$CONTROL_DB") || die 'No se pudo medir el tamano de las bases. No se cambio nada.'
        db_bytes=$DB_BYTES
    fi
    if swap_kb=$(bms_swap_avail_kb "$ROOT_STATE_DIR") && decision=$(bms_swap_decision "$SWAP_MEMINFO_FILE" "$swap_kb"); then
        read -r action mib <<< "$decision"
        [[ $action == ok ]] || swap_bytes=$((mib * 1048576))
    fi
    app_kb=$(du -sk -- "$APP_RUNTIME_DIR" 2>/dev/null | awk '{ print $1 }')
    bms_ascii_match "$app_kb" '^[0-9]{1,12}$' || die "No se pudo medir el tamano de la distribucion instalada ($APP_RUNTIME_DIR). No se cambio nada."
    dist_bytes=$((app_kb * 1024))
    if [[ -z $FROZEN_DIST_DIGEST ]]; then
        tar_bytes=$dist_bytes
        app_bytes=$((2 * dist_bytes))
    else
        app_bytes=$dist_bytes
    fi
    # B-d: the jars and the copy of the installed packages measured in step 1b (0 before it) are added to the same file systems.
    bms_space_needs_ok "$BACKUP_ROOT" "$((db_bytes + dist_bytes + ${PACKAGE_BACKUP_BYTES:-0}))" "$ROOT_STATE_DIR" "$((swap_bytes + tar_bytes))" \
        "$APP_DIR" "$((app_bytes + ${PACKAGE_JAR_BYTES:-0}))" ||
        die "No hay espacio libre suficiente para actualizar: hacen falta unos $db_bytes bytes para copiar las bases, $((swap_bytes / 1048576)) MiB de swap temporal que se creara despues, unos $(( (app_bytes + tar_bytes + dist_bytes) / 1048576 )) MiB para la distribucion (copia congelada, copia nueva y respaldo de la instalada) y 2 GiB de margen en cada sistema de archivos ($BACKUP_ROOT, $ROOT_STATE_DIR, $APP_DIR). Libera espacio (por ejemplo respaldos viejos en $BACKUP_ROOT) y reintenta. No se cambio nada."
}

# The provisioning login (role and password from server.env) and the passfile tenant migrations use (A2).
ensure_provisioner_role() {
    local password host_port
    PROVISIONER=$(config_value DB_PROVISIONING_USER)
    password=$(config_value DB_PROVISIONING_PASSWORD)
    password=${password#\"}
    password=${password%\"}
    valid_role_name "$PROVISIONER" || die 'DB_PROVISIONING_USER invalido en server.env.'
    [[ $PROVISIONER != "$DB_USER" ]] || die 'DB_PROVISIONING_USER debe ser distinto de DB_USER.'
    valid_provisioner_password "$password" ||
        die 'DB_PROVISIONING_PASSWORD debe tener al menos 16 caracteres ASCII imprimibles, sin ":" ni "\".'
    printf '%s' "$password" | bms_role_set_password "$PROVISIONER" "$BMS_PROVISIONER_ATTRIBUTES" ||
        die "No se pudo crear o actualizar el rol $PROVISIONER."
    [[ $PROVISIONER_ADOPTED != true ]] || printf 'Rol %s adoptado: contrasena nueva, escrita en server.env.\n' "$PROVISIONER"
    host_port=$(db_host_port "$(config_value DB_URL)") || die 'No se pudo leer servidor y puerto de DB_URL.'
    read -r MIGRATION_HOST MIGRATION_PORT <<< "$host_port"
    PROVISIONER_PASSFILE=$(mktemp -p "$ROOT_STATE_DIR" pgpass.XXXXXX)
    chmod 600 "$PROVISIONER_PASSFILE"
    printf '%s:%s:*:%s:%s\n' "$MIGRATION_HOST" "$MIGRATION_PORT" "$PROVISIONER" "$password" > "$PROVISIONER_PASSFILE"
    # Read by migration_psql (migrations.sh).
    # shellcheck disable=SC2034
    MIGRATION_LOGIN=$PROVISIONER
    # shellcheck disable=SC2034
    MIGRATION_PASSFILE=$PROVISIONER_PASSFILE
    unset password
}

# The files of the release this update applies one by one, and migrations.sh: checked before anything changes, again
# before applying them. Relative to the trusted tree.
require_release_files() {
    local migration
    [[ -f $TRUSTED_DIR/scripts/ubuntu/migrations.sh ]] || die 'No se encontro scripts/ubuntu/migrations.sh.'
    for migration in \
        database/core/migrations/V003__add_application_user_profile.sql \
        database/core/migrations/V004__add_application_user_code.sql \
        database/core/migrations/V005__create_notifications.sql \
        database/core/migrations/V006__add_application_user_language.sql \
        database/control/migrations/V015__create_server_admins.sql \
        database/control/migrations/V017__create_two_factor.sql \
        database/control/migrations/V018__create_two_factor_email_recovery.sql \
        database/control/migrations/V019__session_second_factor_mark.sql \
        database/control/migrations/V021__create_view_as_sessions.sql \
        database/control/migrations/V022__create_server_translation_usage.sql \
        database/control/migrations/V023__create_server_assistant.sql \
        database/tenant/migrations/V004__create_application_permissions.sql \
        database/tenant/migrations/V005__create_application_user_credentials.sql \
        database/tenant/migrations/V006__create_extensions.sql \
        database/tenant/migrations/V007__create_company_mail_settings.sql \
        database/tenant/migrations/V008__account_reset_throttle.sql \
        database/tenant/migrations/V009__outbound.sql \
        database/tenant/migrations/V010__create_text_translations.sql \
        database/tenant/migrations/V011__create_activity_log.sql \
        database/tenant/migrations/V012__create_two_factor.sql \
        database/tenant/migrations/V013__create_two_factor_email_recovery.sql \
        database/tenant/migrations/V014__session_second_factor_mark.sql \
        database/tenant/migrations/V015__session_switch_origin.sql \
        database/tenant/migrations/V016__two_factor_replace.sql \
        database/tenant/migrations/V017__extension_schema_state.sql \
        database/tenant/migrations/V018__create_assistant.sql \
        database/tenant/migrations/V019__assistant_turn_safety.sql \
        database/tenant/migrations/V020__assistant_preview_hash.sql \
        database/tenant/migrations/V021__assistant_server_people.sql \
        database/tenant/migrations/V022__assistant_attention.sql \
        database/tenant/migrations/V023__create_user_table_prefs.sql \
        database/tenant/migrations/V024__create_server_person_preferences.sql \
        database/tenant/migrations/V025__session_view_as.sql \
        database/tenant/migrations/V026__create_ui_autosave_keys.sql \
        database/tenant/migrations/V027__create_text_intake_usage.sql \
        database/tenant/migrations/V028__create_text_translation_settings.sql \
        database/tenant/migrations/V029__create_text_records.sql \
        database/tenant/migrations/V030__assistant_open_to_users.sql \
        database/tenant/migrations/V031__assistant_drop_orphan_server_people.sql \
        modules/clientes/migrations/V002__require_customer_contact_fields.sql \
        modules/clientes/migrations/V003__add_customer_type.sql \
        modules/clientes/migrations/V004__add_customer_code.sql; do
        [[ -f $TRUSTED_DIR/$migration ]] || die "No se encontro $migration en $TRUSTED_DIR. No se cambio nada."
    done

}

# BEGIN role-layout (scripts/ubuntu/tests extract this block: keep it self-contained)

# Step 0, the read-only half of bms_migrate_role_layout (db-roles.sh), before the build: a server owner role exists and
# every database registered in companies passes the rules, or the update stops here with nothing changed. The owner
# roles are validated and kept in LAYOUT_OWNER_ROLES for the move and for the rollback.
precheck_role_layout() {
    local owners classified rejected
    owners=$(bms_server_owner_roles "$CONTROL_DB") || die 'No se pudieron leer los roles de server owner (o alguno no es un nombre valido). No se cambio nada.'
    [[ -n $owners ]] || die "No hay ningun rol de server owner en $CONTROL_DB. No se cambio nada."
    LAYOUT_OWNER_ROLES=$owners
    LAYOUT_RUNTIME_ATTRIBUTES=$(bms_runtime_attributes "$DB_USER") || die 'No se pudieron leer los atributos del rol del runtime. No se cambio nada.'
    classified=$(bms_classify_tenant_databases "$CONTROL_DB") || die 'No se pudo revisar las bases de las empresas. No se cambio nada.'
    rejected=$(awk '$1 == "reject" { $1 = ""; sub(/^ /, ""); print " - " $0 }' <<< "$classified")
    [[ -z $rejected ]] || die "Estas bases registradas en companies existen pero no cumplen las reglas (corrige su nombre o su dueno, o quita la fila de companies). No se cambio nada:
$rejected"
    report_layout_state "$(awk '$1 == "ok" { print $2, $3 }' <<< "$classified")"
}

# Before the role move: the provisioning login really connects, over TCP, with the password just set and the passfile (the same
# way the migrations will). It gets its CONNECT on the control database and on the first company first (the move grants the
# same later; install.sh revoked CONNECT from PUBLIC). The move has not started: a failure here changes nothing but that
# role's password and those CONNECT grants, and the rollback restores server.env.
check_provisioner_login() {
    local tenants first_tenant database
    tenants=$(bms_tenant_databases "$CONTROL_DB" 2>/dev/null) || tenants=''
    read -r first_tenant _ <<< "$tenants"
    for database in "$CONTROL_DB" ${first_tenant:+"$first_tenant"}; do
        bms_run_script postgres "$(bms_sql_connect_grant)" db="$database" member="$PROVISIONER" ||
            die "No se pudo dar CONNECT en $database al rol $PROVISIONER. No se cambio ningun rol ni permiso de las empresas."
        bms_provisioner_login_check "$database" 2> "$ROOT_STATE_DIR/provisioner-login.err" ||
            die "El login $PROVISIONER no puede conectarse a $database por $MIGRATION_HOST:$MIGRATION_PORT con su contrasena: $(head -n 3 "$ROOT_STATE_DIR/provisioner-login.err" | paste -sd ' ' -). Revisa pg_hba.conf (una regla host scram-sha-256 para ese rol y esa direccion; si DB_URL usa localhost, tambien ::1). No se cambio ningun rol ni permiso: solo la contrasena del rol $PROVISIONER y su CONNECT; server.env se restaura."
    done
    rm -f -- "$ROOT_STATE_DIR/provisioner-login.err"
}

# A1: the runtime role stops being a member of the server owner's role (db-roles.sh, idempotent). The server owner
# roles are the ones step 0 validated and recorded (LAYOUT_OWNER_ROLES): they are read once more only to make sure the
# list did not change while the build ran, and nothing is changed if it did.
migrate_role_layout() {
    local owners_now
    owners_now=$(bms_server_owner_roles "$CONTROL_DB") || die 'No se pudieron leer los roles de server owner antes de cambiar los roles.'
    [[ $owners_now == "$LAYOUT_OWNER_ROLES" ]] ||
        die 'La lista de roles de server owner cambio desde la comprobacion previa (alguien creo o quito un server owner durante la actualizacion). No se cambio ningun rol: vuelve a ejecutar update.sh.'
    LAYOUT_CHANGED=true
    printf 'Organizacion de roles de PostgreSQL (runtime %s, aprovisionamiento %s)...\n' "$DB_USER" "$PROVISIONER"
    bms_migrate_role_layout "$CONTROL_DB" "$DB_USER" "$PROVISIONER" "$LAYOUT_OWNER_ROLES" || die 'No se pudo pasar a la nueva organizacion de roles de PostgreSQL.'
}

# What a previous attempt may have left: how far each company database is from the new layout, and whether the
# provisioning role carries the marks of an attempt. Informs (never stops): the move is idempotent from any such state.
report_layout_state() {
    local tenants=$1 layout database owner pending done_count attempted seen=0 mixed=0 pending_total=0 prov
    prov=$(config_value DB_PROVISIONING_USER)
    prov=${prov:-$DEFAULT_PROVISIONER}
    layout=$(bms_layout_status "$DB_USER" "$prov" "$tenants" 2>/dev/null) || { warn 'no se pudo leer el estado de la organizacion de roles de las empresas.'; return 0; }
    while read -r database owner pending done_count attempted; do
        [[ -n $database ]] || continue
        (( attempted == 0 )) || seen=$((seen + 1))
        pending_total=$((pending_total + pending))
        if (( pending > 0 && done_count > 0 )); then
            mixed=$((mixed + 1))
            printf 'Empresa %s: a medio mover (%s objetos siguen de postgres o del runtime, %s relaciones ya son de %s).\n' "$database" "$pending" "$done_count" "$owner"
        fi
    done <<< "$layout"
    # The marks of a finished move (CONNECT of the provisioning login) stay after every successful update: the state is partial
    # only when something is still pending somewhere AND there are marks of an attempt.
    if (( pending_total > 0 && (seen > 0 || mixed > 0) )); then
        warn "hay huellas de un intento anterior ($seen base(s) con CONNECT de $prov, $mixed a medio mover): la actualizacion es idempotente y continua donde quedo."
    elif (( seen > 0 )); then
        printf 'INFO roles: %s base(s) con el CONNECT de %s de una actualizacion anterior ya terminada; no queda nada por mover.\n' "$seen" "$prov"
    fi
}

# The provisioning login (DB_PROVISIONING_USER, or bms_provisioner by default) for plan_update_config. Without the key in
# server.env, a role of that name that already exists is either what a failed attempt left (server.env was restored,
# the role stayed): it is ADOPTED, with a new password; or something else: the update stops before changing anything.
PLANNED_PROVISIONER=''
PROVISIONER_ADOPTED=false
resolve_provisioner_role() {
    local assessment
    PROVISIONER_ADOPTED=false
    if config_has_key DB_PROVISIONING_USER; then
        PLANNED_PROVISIONER=$(config_value DB_PROVISIONING_USER)
        return 0
    fi
    PLANNED_PROVISIONER=$DEFAULT_PROVISIONER
    assessment=$(bms_provisioner_assess "$DB_USER" "$DEFAULT_PROVISIONER" "$LAYOUT_OWNER_ROLES") ||
        die "No se pudo revisar el rol $DEFAULT_PROVISIONER. No se cambio nada."
    case $assessment in
        absent) ;;
        adoptable*)
            PROVISIONER_ADOPTED=true
            printf 'El rol %s ya existe y no figura en server.env: es lo que dejo un intento anterior (sin objetos ni privilegios inesperados). Se adopta con una contrasena nueva.\n' "$DEFAULT_PROVISIONER" ;;
        *)
            die "Ya existe un rol PostgreSQL $DEFAULT_PROVISIONER que no figura en server.env y no es lo que deja un intento anterior: ${assessment#unexpected: }. Si es de BMS, agrega DB_PROVISIONING_USER=$DEFAULT_PROVISIONER y DB_PROVISIONING_PASSWORD (la de ese rol) a server.env; si no, renombralo o quitale eso. No se cambio nada." ;;
    esac
}

# Everything update.sh applies to the control database (it belongs to the PostgreSQL superuser): every control migration
# of the tree, in order (the migrations other packages add, V016 and later, need no new line here), the grants. Run
# with MIGRATION_ROLE empty from TRUSTED_DIR. The rehearsal runs this same function with apply_migration and
# migration_psql replaced by ones that print the SQL.
control_migration_steps() {
    local migration
    while IFS= read -r migration; do
        apply_migration "$CONTROL_DB" control "$migration"
    done < <(sorted_migrations database/control/migrations)
    apply_migration "$CONTROL_DB" core database/core/migrations/V003__add_application_user_profile.sql
    apply_migration "$CONTROL_DB" core database/core/migrations/V004__add_application_user_code.sql
    apply_migration "$CONTROL_DB" core database/core/migrations/V006__add_application_user_language.sql
    migration_psql "$CONTROL_DB" -v ON_ERROR_STOP=1 -v db_user="$DB_USER" -v provisioner="$PROVISIONER" <<'SQL'
GRANT UPDATE (display_name, email) ON application_users TO :"db_user";
GRANT SELECT, UPDATE (user_code) ON application_users TO :"db_user";
GRANT UPDATE (language) ON application_users TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON password_reset_codes TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON companies TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON server_modules TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON server_settings TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON public_domains TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON server_owner_company_sessions TO :"db_user";
-- Read-only observation sessions ("ver como", control V021): created, ended and pruned by the runtime.
GRANT SELECT, INSERT, UPDATE, DELETE ON view_as_sessions TO :"db_user";
-- What the server pays to the translator (control V022): added, changed and pruned (months older than 13) by the runtime user.
GRANT SELECT, INSERT, UPDATE, DELETE ON server_translation_usage TO :"db_user";
-- The assistant in Server mode (control V023): ordinary tables, except the messages, which the runtime only reads and appends.
GRANT SELECT, INSERT, UPDATE, DELETE ON assistant_conversations, assistant_pending_calls, assistant_usage TO :"db_user";
GRANT SELECT, INSERT ON assistant_messages TO :"db_user";
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON assistant_messages FROM :"db_user";
GRANT USAGE, SELECT ON SEQUENCE assistant_messages_id_seq TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON company_links TO :"db_user";
-- Server administrators (control V015): created by the owner from the app; no PostgreSQL role.
GRANT INSERT (id, postgres_role, is_active, display_name, email) ON application_users TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON server_admins, server_admin_permissions, server_admin_companies, server_workspace_staff TO :"db_user";
REVOKE INSERT ON core_update_requests FROM :"db_user";
GRANT SELECT ON core_update_requests TO :"db_user";
GRANT INSERT (target_version, from_version, requested_by) ON core_update_requests TO :"db_user";
GRANT USAGE ON SEQUENCE core_update_requests_id_seq TO :"db_user";
GRANT SELECT, INSERT, UPDATE ON server_extensions, extension_operations, extension_operation_targets TO :"db_user";
GRANT SELECT, INSERT ON extension_unsigned_authorizations TO :"db_user";
GRANT USAGE ON SEQUENCE extension_unsigned_authorizations_id_seq, extension_operations_id_seq TO :"db_user";
-- The server audit is append-only for the runtime role (ACTIVITY_LOG.md section 9).
REVOKE UPDATE, DELETE, TRUNCATE ON provisioning_audit_log FROM :"db_user";
GRANT SELECT, INSERT ON provisioning_audit_log TO :"db_user";
-- Commit pin of core updates (control V016, SIGNING.md), when that migration is part of this release.
SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = 'public.core_update_requests'::regclass
               AND attname = 'target_commit' AND NOT attisdropped) AS has_commit_pin \gset
\if :has_commit_pin
GRANT INSERT (target_version, from_version, requested_by, target_commit) ON core_update_requests TO :"db_user";
\endif
-- Two-step verification of the server owner and administrators (control V017, TWO_FACTOR.md). The data key that seals
-- their secrets is only read and created by the runtime role, never replaced or deleted.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON tenant_data_keys FROM :"db_user";
GRANT SELECT, INSERT ON tenant_data_keys TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON application_user_two_factor, application_user_recovery_codes TO :"db_user";
-- Delayed recovery by email (control V018): the record of every process, never deleted by the runtime role.
REVOKE DELETE, TRUNCATE, REFERENCES, TRIGGER ON application_user_2fa_email_recovery FROM :"db_user";
GRANT SELECT, INSERT, UPDATE ON application_user_2fa_email_recovery TO :"db_user";
SQL
}

apply_control_migrations() {
    require_release_files
    # Rutas relativas de aqui en adelante: SQL y migrations.sh se leen del directorio confiable.
    cd "$TRUSTED_DIR"
    MIGRATION_ROLE=''
    control_migration_steps
    cd /
}

# Everything update.sh applies to the company database [tenant_db] (MIGRATION_ROLE is its owner's role).
tenant_migration_steps() {
    local tenant_db=$1 migration
    apply_migration "$tenant_db" clientes modules/clientes/migrations/V002__require_customer_contact_fields.sql
    apply_migration "$tenant_db" clientes modules/clientes/migrations/V003__add_customer_type.sql
    apply_migration "$tenant_db" clientes modules/clientes/migrations/V004__add_customer_code.sql
    apply_migration "$tenant_db" tenant database/tenant/migrations/V004__create_application_permissions.sql
    apply_migration "$tenant_db" tenant database/tenant/migrations/V005__create_application_user_credentials.sql
    apply_migration "$tenant_db" core database/core/migrations/V003__add_application_user_profile.sql
    apply_migration "$tenant_db" core database/core/migrations/V005__create_notifications.sql
    apply_migration "$tenant_db" core database/core/migrations/V006__add_application_user_language.sql
    # Tenant V006 and later, every one of the tree in order (they are idempotent; the server's startup catch-up records
    # them under the same module and version, so neither side applies one twice). V001-V005 are not idempotent and
    # stay as above: an old company may lack their history rows.
    while IFS= read -r migration; do
        apply_migration "$tenant_db" tenant "$migration"
    done < <(sorted_migrations database/tenant/migrations 6)
    migration_psql "$tenant_db" -v ON_ERROR_STOP=1 -v db_user="$DB_USER" <<'SQL'
GRANT SELECT, INSERT, UPDATE ON application_users TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON password_reset_codes TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON application_permissions, application_user_permissions TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON application_user_credentials TO :"db_user";
GRANT SELECT, INSERT, DELETE, UPDATE (read_at) ON notifications TO :"db_user";
-- The company's data key (tenant V006) is only read and created by the runtime role, never replaced or deleted.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON tenant_data_keys FROM :"db_user";
GRANT SELECT, INSERT ON tenant_data_keys TO :"db_user";
GRANT SELECT, INSERT, UPDATE ON tenant_extensions TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_extension_settings, tenant_extension_objects TO :"db_user";
GRANT SELECT, INSERT, UPDATE ON company_mail_settings TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON account_reset_throttle TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON outbound_events, outbound_links, integration_connections TO :"db_user";
GRANT USAGE, SELECT ON SEQUENCE outbound_events_id_seq TO :"db_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON text_translations TO :"db_user";
-- Two-step verification of the company's users (tenant V012, TWO_FACTOR.md) and its delayed recovery by email
-- (tenant V013, never deleted by the runtime role).
GRANT SELECT, INSERT, UPDATE, DELETE ON application_user_two_factor, application_user_recovery_codes TO :"db_user";
REVOKE DELETE, TRUNCATE, REFERENCES, TRIGGER ON application_user_2fa_email_recovery FROM :"db_user";
GRANT SELECT, INSERT, UPDATE ON application_user_2fa_email_recovery TO :"db_user";
-- In-app assistant (tenant V018, GLOBAL_AGENT.md): its messages are only read and appended by the runtime user.
GRANT SELECT, INSERT, UPDATE, DELETE ON assistant_settings, assistant_conversations, assistant_pending_calls, assistant_usage TO :"db_user";
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON assistant_messages FROM :"db_user";
GRANT SELECT, INSERT ON assistant_messages TO :"db_user";
GRANT USAGE, SELECT ON SEQUENCE assistant_messages_id_seq TO :"db_user";
-- Table order per user (tenant V023) and preferences of server people (tenant V024): ordinary tables for the runtime user.
GRANT SELECT, INSERT, UPDATE, DELETE ON application_user_table_prefs, server_person_table_prefs TO :"db_user";
-- The generic preferences (tenant V024) are only read, added and changed: the runtime user never deletes them.
REVOKE DELETE ON application_preferences FROM :"db_user";
GRANT SELECT, INSERT, UPDATE ON application_preferences TO :"db_user";
-- Keys of the idempotent creation of the automatic save of forms (tenant V026): ordinary table for the runtime user.
GRANT SELECT, INSERT, UPDATE, DELETE ON ui_autosave_keys TO :"db_user";
-- Daily use of the free-text translator (tenant V027): read, added and changed by the runtime user.
GRANT SELECT, INSERT, UPDATE ON text_intake_usage TO :"db_user";
-- How the company is translated (tenant V028): its one row is read, added and changed by the runtime user.
GRANT SELECT, INSERT, UPDATE ON text_translation_settings TO :"db_user";
-- Free text of the records (tenant V029): the queue and the cache of each record are added, changed and deleted (cleanup) by the runtime user.
GRANT SELECT, INSERT, UPDATE, DELETE ON text_record_queue, text_record_cache TO :"db_user";
-- Activity log (tenant V011, ACTIVITY_LOG.md): append-only, the runtime user only reads and appends.
GRANT SELECT, INSERT ON activity_log, activity_log_chain TO :"db_user";
GRANT USAGE ON SEQUENCE activity_log_id_seq TO :"db_user";
SQL
}

# A2: company migrations run as the database owner's role through the provisioning login (migrations.sh), never as
# the superuser, and only on databases bms_tenant_databases accepts (name bms_<code>, owned by a server owner role).
apply_tenant_migrations() {
    local tenants tenant_db owner
    cd "$TRUSTED_DIR"
    tenants=$(bms_tenant_databases "$CONTROL_DB") || die 'No se pudo leer la lista de empresas (companies); no se migro ninguna base.'
    while read -r tenant_db owner; do
        [[ -n $tenant_db ]] || continue
        MIGRATION_ROLE=$owner
        tenant_migration_steps "$tenant_db"
    done <<< "$tenants"
    # shellcheck disable=SC2034
    MIGRATION_ROLE=''
    cd /
}

# The rehearsal's hook (rehearse.sh): the psql script of everything the two functions above would run for [kind]
# (control or tenant) in [database], printed instead of executed, by the same functions with apply_migration and
# migration_psql replaced inside a subshell. The grant blocks come out of their own heredocs.
bms_rehearse_steps_sql() {
    local kind=$1 database=$2
    (
        cd "$TRUSTED_DIR" || exit 1
        # shellcheck disable=SC2329 # called by the steps functions
        apply_migration() {
            local script
            script=$(bms_migration_script "$2" "$3") || exit 1
            printf '%s\n' "$script"
        }
        # shellcheck disable=SC2329 # called by the steps functions
        migration_psql() {
            local name value
            shift
            while (( $# > 0 )); do
                if [[ $1 == -v && $# -ge 2 ]]; then
                    name=${2%%=*}
                    value=${2#*=}
                    shift 2
                    [[ $name == ON_ERROR_STOP ]] || bms_psql_set "$name" "$value" || exit 1
                else
                    printf 'ERROR: argumento de psql no admitido en el ensayo: %q\n' "$1" >&2
                    exit 1
                fi
            done
            cat
        }
        if [[ $kind == control ]]; then control_migration_steps; else tenant_migration_steps "$database"; fi
    )
}

# The rollback's server state, from what was recorded BEFORE anything changed (BACKUP_DIR, LAYOUT_OWNER_ROLES): server.env
# comes back from its copy, and the runtime role is a member of the server owner roles again. No query decides anything.
# Returns 1 when something could not be restored (it still tries everything).
# shellcheck disable=SC2329 # called from the EXIT trap
rollback_config_and_roles() {
    local code=0 owner_list=()
    if [[ -n $BACKUP_DIR && -f $BACKUP_DIR/server.env ]]; then
        install -m 600 -o root -g root "$BACKUP_DIR/server.env" "$CONFIG_FILE" || { printf 'ERROR: no se pudo restaurar %s desde %s/server.env.\n' "$CONFIG_FILE" "$BACKUP_DIR" >&2; code=1; }
    fi
    if [[ $LAYOUT_CHANGED == true ]]; then
        # The move clears CREATEDB, CREATEROLE and the like of the runtime role: the previous release had them.
        if [[ -n $LAYOUT_RUNTIME_ATTRIBUTES ]]; then
            bms_restore_runtime_attributes "$DB_USER" "$LAYOUT_RUNTIME_ATTRIBUTES" || {
                printf 'ERROR: no se pudieron devolver al rol %s sus atributos (%s). A mano: sudo -u postgres psql -c '"'"'ALTER ROLE "%s" %s'"'"'\n' "$DB_USER" "$LAYOUT_RUNTIME_ATTRIBUTES" "$DB_USER" "$LAYOUT_RUNTIME_ATTRIBUTES" >&2
                code=1
            }
        fi
        read -r -a owner_list <<< "${LAYOUT_OWNER_ROLES//$'\n'/ }"
        # The previous release creates companies by SET ROLE from the runtime role: it needs the membership back.
        if bms_restore_runtime_membership "$DB_USER" ${owner_list[@]+"${owner_list[@]}"}; then
            printf 'El rol %s vuelve a ser miembro del rol del server owner (como en la version anterior).\n' "$DB_USER" >&2
        else
            printf 'ERROR: no se pudo devolver al rol %s su pertenencia al rol del server owner.\n' "$DB_USER" >&2
            code=1
        fi
    fi
    return "$code"
}

# END role-layout

# Instalaciones anteriores dejaban /opt/bms como home de bms: ese usuario podia plantar enlaces
# simbolicos donde root escribe. Se deja el directorio en manos de root y bms pasa a /opt/bms/home.
# Debe ejecutarse antes de cualquier otra escritura de root en APP_DIR.
harden_app_dir() {
    local entry name legacy_owner
    # Primero se cierra el directorio: desde aqui bms ya no puede crear ni renombrar entradas en el.
    chown root:root "$APP_DIR"
    chmod 755 "$APP_DIR"
    install -d -m 700 -o root -g root "$ROOT_STATE_DIR"

    # Los directorios de bms deben ser directorios reales, no enlaces.
    for name in source company-backups company-files server-modules server-extensions; do
        [[ ! -L $APP_DIR/$name ]] || die "$APP_DIR/$name es un enlace simbolico; no es seguro continuar."
    done

    # Hogar nuevo de bms.
    if [[ -L $APP_HOME_DIR ]]; then
        rm -f -- "$APP_HOME_DIR"
    fi
    if [[ ! -d $APP_HOME_DIR ]]; then
        rm -rf --one-file-system -- "$APP_HOME_DIR"
        mkdir -m 700 -- "$APP_HOME_DIR"
    fi
    chown -h bms:bms "$APP_HOME_DIR"
    chmod 700 "$APP_HOME_DIR"

    # Mueve las entradas ocultas (.gradle, .cache, .config...) sin seguir enlaces: rename no los sigue.
    for entry in "$APP_DIR"/.[!.]* "$APP_DIR"/..?*; do
        [[ -e $entry || -L $entry ]] || continue
        name=${entry##*/}
        if [[ -e $APP_HOME_DIR/$name || -L $APP_HOME_DIR/$name ]]; then
            continue
        fi
        mv -T -- "$entry" "$APP_HOME_DIR/$name"
    done
    if [[ $(getent passwd bms | cut -d: -f6) != "$APP_HOME_DIR" ]]; then
        # usermod rechaza cambiar el directorio si bms tiene procesos (el servicio corre);
        # no es fatal: Gradle recibe HOME explicito y el cambio se reintenta en la siguiente actualizacion.
        if usermod -d "$APP_HOME_DIR" bms; then
            printf 'bms ahora usa %s como directorio personal.\n' "$APP_HOME_DIR"
        else
            printf 'AVISO: no se pudo cambiar el directorio personal de bms (servicio en uso); se reintentara.\n' >&2
        fi
    fi

    # Swap heredado: se desactiva sin seguir enlaces y se elimina.
    if [[ -e $LEGACY_SWAP_FILE || -L $LEGACY_SWAP_FILE ]]; then
        if [[ ! -L $LEGACY_SWAP_FILE ]] && awk 'NR > 1 { print $1 }' /proc/swaps | grep -Fxq "$LEGACY_SWAP_FILE"; then
            swapoff "$LEGACY_SWAP_FILE"
        fi
        rm -f -- "$LEGACY_SWAP_FILE"
    fi

    # Entradas que root usa directamente en APP_DIR: se eliminan si son enlaces o no son de root.
    # build-tree es del usuario de compilacion y se recrea en cada actualizacion.
    for name in update-logs backups app.new app.previous web.new web.previous build-tree; do
        entry=$APP_DIR/$name
        [[ -e $entry || -L $entry ]] || continue
        legacy_owner=$(stat -c %u -- "$entry")
        if [[ -L $entry || $legacy_owner != 0 || $name == build-tree ]]; then
            rm -rf --one-file-system -- "$entry"
        fi
    done
    # Respaldos antiguos de root: se mueven al nuevo lugar si es un directorio real.
    if [[ -d $APP_DIR/backups && ! -L $APP_DIR/backups && ! -e $BACKUP_ROOT ]]; then
        mv -T -- "$APP_DIR/backups" "$BACKUP_ROOT"
    fi
    install -d -m 700 -o root -g root "$BACKUP_ROOT" "$BUILD_LOG_DIR" "$NGINX_BACKUP_DIR"
}

# A3: the user that compiles. BMS_BUILD_USER=bms in server.env goes back to compiling as the service user (only as
# a way out if the separate user ever fails on a server; SELF_HOSTING.md section 15). Its home starts empty: nothing
# is taken from the service user's home (a Gradle or npm setting, init script, cache entry or JDK the service user
# could have planted there would run in every build), and the build-only caches left there are removed.
ensure_build_user() {
    local name
    BUILD_USER=$(config_value BMS_BUILD_USER)
    BUILD_USER=${BUILD_USER:-$DEFAULT_BUILD_USER}
    valid_build_user "$BUILD_USER" || die 'BMS_BUILD_USER invalido en server.env.'
    if [[ $BUILD_USER == bms ]]; then
        warn 'BMS_BUILD_USER=bms: se compila con el usuario del servicio (sin separacion).'
        BUILD_HOME=$APP_HOME_DIR
        return
    fi
    if ! id "$BUILD_USER" >/dev/null 2>&1; then
        useradd --system --user-group --no-create-home --home-dir "$BUILD_HOME_DIR" --shell /usr/sbin/nologin "$BUILD_USER"
        printf 'Usuario de compilacion creado: %s\n' "$BUILD_USER"
    fi
    [[ $(id -u "$BUILD_USER") != 0 ]] || die "$BUILD_USER no puede ser root."
    [[ " $(id -nG "$BUILD_USER") " != *' bms '* ]] || die "$BUILD_USER no debe pertenecer al grupo bms."
    BUILD_HOME=$BUILD_HOME_DIR
    # A home without the marker (new, or filled by an earlier version that imported the service user's caches) is
    # emptied once.
    if [[ -L $BUILD_HOME || ! -d $BUILD_HOME || ! -f $BUILD_HOME/.bms-build-home-v2 || -L $BUILD_HOME/.bms-build-home-v2 ]]; then
        rm -rf --one-file-system -- "$BUILD_HOME"
        mkdir -m 700 -- "$BUILD_HOME"
        : > "$BUILD_HOME/.bms-build-home-v2"
        chmod 644 "$BUILD_HOME/.bms-build-home-v2"
    fi
    chown -h "$BUILD_USER:$BUILD_USER" "$BUILD_HOME"
    chmod 700 "$BUILD_HOME"
    chown -h root:root "$BUILD_HOME/.bms-build-home-v2"
    for name in .gradle .konan .kotlin .m2 .npm .yarn; do
        if [[ -e $APP_HOME_DIR/$name || -L $APP_HOME_DIR/$name ]]; then
            rm -rf --one-file-system -- "${APP_HOME_DIR:?}/$name"
            printf 'Cache de compilacion de bms eliminada: %s\n' "$APP_HOME_DIR/$name"
        fi
    done
}

# Opcional (opt-in): en vez de compilar la webapp (webpack no cabe en 4 GB de RAM), descarga la
# distribucion que el CI (.github/workflows/build.yml) publico para este mismo commit en el release
# "web-dist" de GitHub. Se activa con WEB_DIST_FROM_CI=true en /etc/bms/server.env (o en el
# entorno). Si algo falla (sin paquete para ese sha, sin red, firma, checksum o contenido invalidos) devuelve 1
# y el llamador compila como siempre. Deja la ruta en WEB_DIST (un directorio de root).
# curl corre como el usuario de compilacion (no como root) pero escribe por su salida en archivos de un directorio
# propio de root: root nunca abre una ruta de ese usuario. Con la llave publica de root WEB_DIST_PUBLIC_KEY instalada,
# la firma Ed25519 del .sha256 es obligatoria. El hash se calcula sobre la copia de root, y root extrae esa copia
# solo si su listado no tiene enlaces, archivos especiales ni rutas fuera del directorio (dist.sh).
fetch_ci_web_dist() {
    local sha=$1 base name dir expected actual
    base=$(config_value WEB_DIST_BASE_URL)
    base=${base:-https://github.com/alexcalbri/BMS/releases/download/web-dist}
    bms_ascii_match "$base" '^https://[A-Za-z0-9./_-]+$' || { warn 'WEB_DIST_BASE_URL invalida.'; return 1; }
    command -v curl >/dev/null 2>&1 || { warn 'no hay curl para descargar la webapp del CI.'; return 1; }
    name=web-$sha.tar.gz
    dir=$(mktemp -d -p "$ROOT_STATE_DIR" webdist.XXXXXX) || return 1
    CI_WEB_DIR=$dir
    printf 'Descargando la webapp compilada por el CI (%s)...\n' "$name"
    ci_download() {
        runuser -u "$BUILD_USER" -- env -i PATH=/usr/bin:/bin HOME="$BUILD_HOME" \
            curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
            --retry 3 --retry-delay 5 --connect-timeout 15 --max-time "$2" --max-filesize "$3" -o - "$base/$1"
    }
    # --fail: un 404 (el CI aun no publica ese commit) cuenta como error y se compila.
    ci_download "$name" 600 209715200 > "$dir/package.tar.gz" || return 1
    ci_download "$name.sha256" 60 4096 > "$dir/sha256" || return 1
    if [[ -e $WEB_DIST_PUBLIC_KEY || -L $WEB_DIST_PUBLIC_KEY ]]; then
        if ! is_root_private_file "$WEB_DIST_PUBLIC_KEY"; then
            warn "$WEB_DIST_PUBLIC_KEY existe pero no es un archivo solo de root; no se usa la webapp del CI."
            return 1
        fi
        if ! ci_download "$name.sha256.sig" 60 4096 > "$dir/sig"; then
            warn 'la webapp del CI no tiene firma (.sha256.sig) y la firma es obligatoria con la llave instalada.'
            return 1
        fi
        if ! openssl pkeyutl -verify -rawin -pubin -inkey "$WEB_DIST_PUBLIC_KEY" -in "$dir/sha256" -sigfile "$dir/sig" >/dev/null 2>&1; then
            warn 'la firma de la webapp del CI no es valida.'
            return 1
        fi
        printf 'Firma de la webapp del CI verificada.\n'
    else
        warn "no hay llave de firma de la webapp ($WEB_DIST_PUBLIC_KEY): se usa sin firma, solo con su checksum."
    fi
    stop_build_user_processes
    # El .sha256 (verificado) debe nombrar exactamente este paquete; se compara el hash de la copia de root.
    expected=$(awk -v n="$name" '$2 == n || $2 == "*" n { print $1; exit }' "$dir/sha256")
    bms_ascii_match "$expected" '^[0-9a-f]{64}$' || { warn 'checksum del CI ilegible.'; return 1; }
    actual=$(sha256sum -- "$dir/package.tar.gz" | awk '{print $1}')
    [[ $actual == "$expected" ]] || { warn 'el checksum de la webapp del CI no coincide.'; return 1; }
    install -d -m 700 -o root -g root "$dir/dist" || return 1
    bms_extract_checked "$dir/package.tar.gz" "$dir/dist" -z || { warn 'el paquete de la webapp del CI tiene enlaces, archivos especiales o rutas no permitidas.'; return 1; }
    [[ -f $dir/dist/index.html && -f $dir/dist/webApp.js ]] || { warn 'la webapp del CI esta incompleta.'; return 1; }
    WEB_DIST=$dir/dist
    WEB_DIST_ROOT_OWNED=true
}

# The new release is healthy when it answers HTTP, its log since the start says it verified its PostgreSQL connection
# and has no PostgreSQL permission or authentication error (the startup catch-up connects to every company with the
# provisioning login), and the runtime role and the provisioning login still reach every database (db-roles.sh).
# Without [since] (the rollback's check of the previous release) only HTTP.
backend_answers() {
    local since=${1:-} log
    for _ in {1..30}; do
        if systemctl is-active --quiet "$SERVICE_NAME" &&
            curl --noproxy '*' --fail --silent --show-error --max-time 5 "http://127.0.0.1:$APP_PORT/" >/dev/null; then
            break
        fi
        sleep 3
    done
    systemctl is-active --quiet "$SERVICE_NAME" || return 1
    curl --noproxy '*' --fail --silent --max-time 5 --output /dev/null "http://127.0.0.1:$APP_PORT/" || return 1
    [[ -n $since ]] || return 0
    sleep 15
    log=$(journalctl -u "$SERVICE_NAME" --since "@$since" --no-pager -o cat 2>/dev/null) || log=''
    if ! grep -q 'PostgreSQL connection verified' <<< "$log"; then
        printf 'ERROR: el servidor no registro "PostgreSQL connection verified" al arrancar.\n' >&2
        return 1
    fi
    if grep -Eiq 'permission denied for|must be owner of|password authentication failed|permission denied to set role' <<< "$log"; then
        printf 'ERROR: el servidor registro errores de permisos de PostgreSQL al arrancar:\n' >&2
        grep -Ei 'permission denied for|must be owner of|password authentication failed|permission denied to set role' <<< "$log" | head -n 10 >&2
        return 1
    fi
    bms_verify_role_access "$CONTROL_DB" "$DB_USER" "$PROVISIONER" "$(bms_tenant_databases "$CONTROL_DB" 2>/dev/null)"
}

# The site serves the web app's index.html and sends /auth/login to the backend (400 for an empty login), for [name].
nginx_serves_app() {
    local scheme=$1 domain=$2 port=80 body status
    [[ $scheme == https ]] && port=443
    for _ in {1..5}; do
        body=$(curl --noproxy '*' --silent --max-time 15 --resolve "$domain:$port:127.0.0.1" "$scheme://$domain/" 2>/dev/null) || body=''
        status=$(curl --noproxy '*' --silent --max-time 15 --resolve "$domain:$port:127.0.0.1" --output /dev/null \
            --write-out '%{http_code}' --header 'Content-Type: application/json' --data '{}' "$scheme://$domain/auth/login" 2>/dev/null) || status=000
        if [[ $body == "$(cat "$WEB_RUNTIME_DIR/index.html")" && $status == 400 ]]; then
            return 0
        fi
        sleep 2
    done
    return 1
}

# Every name the site serves answers as the app.
nginx_serves_all() {
    local scheme=$1 names=$2 name
    for name in $names; do
        nginx_serves_app "$scheme" "$name" || { warn "el nombre $name no sirve la app con la configuracion nueva."; return 1; }
    done
}

# A5: the BMS site is written again from nginx-site.sh (every server_name, scheme and certificate of the live one),
# with the limits file and the catch-all server. A live site with lines no installer wrote (local edits) is NOT
# replaced: the proposal and the diff are printed and kept, only the limits file (zones, used by nothing else) is
# added; BMS_NGINX_REPLACE_SITE=yes in the environment replaces it anyway. On a failed nginx -t or any served name
# that no longer serves the app, the previous files come back (the limits file stays: unused zones are harmless).
# Never fatal: the old configuration keeps working.
configure_nginx() {
    local params scheme domain cert names stamp backup new taken ports='' file http3 unknown
    if [[ ! -f $NGINX_SITE || -L $NGINX_SITE ]]; then
        warn "no se encontro $NGINX_SITE (o es un enlace); no se cambia Nginx."
        return 0
    fi
    if ! params=$(bms_nginx_site_params "$NGINX_SITE"); then
        warn "$NGINX_SITE no parece el sitio BMS del instalador; no se cambia Nginx."
        return 0
    fi
    read -r scheme domain cert <<< "$params"
    names=$(bms_nginx_site_names "$NGINX_SITE")
    [[ -n $names ]] || names=$domain
    if [[ $scheme == https && ! -f /etc/letsencrypt/live/$cert/fullchain.pem ]]; then
        warn "no se encontro el certificado /etc/letsencrypt/live/$cert; no se cambia Nginx."
        return 0
    fi
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    backup=$NGINX_BACKUP_DIR/$stamp
    install -d -m 700 -o root -g root "$backup"
    for file in "$NGINX_SITE" "$BMS_NGINX_LIMITS_FILE" "$BMS_NGINX_CATCHALL_SITE"; do
        [[ -f $file ]] && cp -a -- "$file" "$backup/${file//\//_}"
    done
    [[ -L /etc/nginx/sites-enabled/bms-default ]] && touch "$backup/catchall-enabled"
    new=$backup/proposed-site
    http3=no
    bms_nginx_has_http3 && http3=yes
    BMS_NGINX_HTTP2_DIRECTIVE=no
    bms_nginx_has_http2_directive && BMS_NGINX_HTTP2_DIRECTIVE=yes
    bms_nginx_site "$scheme" "$names" "$cert" "$WEB_RUNTIME_DIR" "$ACME_ROOT" "$APP_PORT" "$http3" > "$new"
    install -d -m 755 -o root -g root "$BMS_NGINX_LOCAL_DIR"
    bms_nginx_limits > "$BMS_NGINX_LIMITS_FILE.tmp"
    chmod 644 "$BMS_NGINX_LIMITS_FILE.tmp"
    mv -f -- "$BMS_NGINX_LIMITS_FILE.tmp" "$BMS_NGINX_LIMITS_FILE"
    if cmp -s "$new" "$NGINX_SITE"; then
        rm -rf -- "$backup"
        nginx -t >/dev/null 2>&1 && systemctl reload nginx
        return 0
    fi
    unknown=$(bms_nginx_unknown_lines "$NGINX_SITE")
    if [[ -n $unknown && ${BMS_NGINX_REPLACE_SITE:-} != yes ]]; then
        warn "$NGINX_SITE tiene lineas que ningun instalador de BMS escribio (cambios locales); NO se reemplaza."
        printf 'Lineas propias:\n%s\n' "$(head -n 40 <<< "$unknown")" >&2
        printf 'Diferencias con la configuracion nueva (propuesta en %s):\n' "$new" >&2
        diff -u "$NGINX_SITE" "$new" | head -n 200 >&2 || true
        printf 'Pasa los cambios locales a %s/*.conf y ejecuta update.sh con BMS_NGINX_REPLACE_SITE=yes para aplicarla.\n' "$BMS_NGINX_LOCAL_DIR" >&2
        if nginx -t >/dev/null 2>&1; then systemctl reload nginx; fi
        return 0
    fi
    # Puertos del servidor por defecto que ya usa otro sitio (por ejemplo el "default" de Ubuntu).
    taken=$(nginx -T 2>/dev/null | bms_nginx_taken_default_ports) || taken='80 443'
    [[ " $taken " == *' 80 '* ]] || ports='80'
    [[ $scheme != https || " $taken " == *' 443 '* ]] || ports+=' 443'
    install -m 644 -o root -g root "$new" "$NGINX_SITE"
    if [[ -n ${ports// /} ]]; then
        bms_nginx_catchall "$ports" > "$BMS_NGINX_CATCHALL_SITE"
        chmod 644 "$BMS_NGINX_CATCHALL_SITE"
        ln -sfn "$BMS_NGINX_CATCHALL_SITE" /etc/nginx/sites-enabled/bms-default
    else
        rm -f /etc/nginx/sites-enabled/bms-default "$BMS_NGINX_CATCHALL_SITE"
    fi
    [[ " $taken " == *' 80 '* ]] &&
        warn 'otro sitio de Nginx ya es default_server en el puerto 80 (normalmente /etc/nginx/sites-enabled/default de Ubuntu): los nombres desconocidos siguen recibiendo ese sitio. Si no lo usas: sudo rm /etc/nginx/sites-enabled/default && sudo bash update.sh'
    if nginx -t >/dev/null 2>&1 && systemctl reload nginx && nginx_serves_all "$scheme" "$names"; then
        printf 'Nginx actualizado (limites de cuerpo, limites por direccion, servidor por defecto, cabeceras) para: %s\n' "$names"
        prune_old "$NGINX_BACKUP_DIR" '20*' "$KEEP_BACKUPS"
        return 0
    fi
    warn "la configuracion nueva de Nginx fallo (nginx -t o la comprobacion de algun nombre); se restaura la anterior ($backup)."
    nginx -t 2>&1 | tail -n 5 >&2 || true
    for file in "$NGINX_SITE" "$BMS_NGINX_CATCHALL_SITE"; do
        if [[ -f $backup/${file//\//_} ]]; then
            cp -a -- "$backup/${file//\//_}" "$file"
        else
            rm -f -- "$file"
        fi
    done
    if [[ -f $backup/catchall-enabled ]]; then
        ln -sfn "$BMS_NGINX_CATCHALL_SITE" /etc/nginx/sites-enabled/bms-default
    else
        rm -f /etc/nginx/sites-enabled/bms-default
    fi
    if ! { nginx -t >/dev/null 2>&1 && systemctl reload nginx; }; then
        warn 'Nginx no acepta ni la configuracion anterior; revisa sudo nginx -t.'
    fi
}

# shellcheck disable=SC2329 # called from the EXIT trap
print_database_restore_help() {
    [[ -n $BACKUP_DIR && -d $BACKUP_DIR/db ]] || return 0
    printf '\nLas bases NO se restauraron (no es automatico). Copia previa a la actualizacion: %s/db\n' "$BACKUP_DIR" >&2
    printf 'Solo si una migracion dejo datos mal (borra lo escrito despues de la copia), con el servicio detenido:\n' >&2
    printf '  sudo systemctl stop bms\n' >&2
    printf '  sudo -u postgres dropdb --force <base>\n' >&2
    printf '  sudo -u postgres pg_restore --create --exit-on-error -d postgres %s/db/<base>.dump\n' "$BACKUP_DIR" >&2
    printf '  (--create vuelve a crear la base con su dueno y sus permisos de CONNECT; los roles deben existir:\n' >&2
    printf '   %s/db/roles.sql tiene todos)\n' "$BACKUP_DIR" >&2
    printf '  sudo systemctl start bms\n' >&2
    printf 'La copia es de antes del cambio de roles: corrige la causa y vuelve a ejecutar update.sh (vuelve a ordenar\n' >&2
    printf 'los roles y migra). Detalle en SELF_HOSTING.md, seccion 15.\n' >&2
}

# Root helpers and their units as they were before this update (L5): the previous release's update requests keep
# going to the helper that release expects. /usr/local/lib/bms holds keys too: only mirror.sh is saved and restored.
readonly HELPER_FILES=(
    /usr/local/sbin/bms-domains-sync /usr/local/sbin/bms-core-update /usr/local/sbin/bms-backup /usr/local/sbin/bms-mail /usr/local/lib/bms/mirror.sh
    /etc/systemd/system/bms-domains.service /etc/systemd/system/bms-domains.timer
    /etc/systemd/system/bms-domains-renew.service /etc/systemd/system/bms-domains-renew.timer
    /etc/systemd/system/bms-core-update.service /etc/systemd/system/bms-core-update.timer
    /etc/systemd/system/bms-backup.service /etc/systemd/system/bms-backup.timer
)
readonly HELPER_DROPINS=(bms-domains.service.d bms-domains-renew.service.d bms-backup.service.d)

backup_helpers() {
    local dir=$1 file
    install -d -m 700 -o root -g root "$dir/helpers"
    for file in "${HELPER_FILES[@]}"; do
        [[ -f $file && ! -L $file ]] && cp -a -- "$file" "$dir/helpers/${file//\//_}"
    done
    for file in "${HELPER_DROPINS[@]}"; do
        [[ -d /etc/systemd/system/$file ]] && cp -a -- "/etc/systemd/system/$file" "$dir/helpers/$file"
    done
    return 0
}

# shellcheck disable=SC2329 # called from the EXIT trap
restore_helpers() {
    local dir=$1 file unit
    [[ -d $dir/helpers ]] || return 0
    for file in "${HELPER_FILES[@]}"; do
        if [[ -f $dir/helpers/${file//\//_} ]]; then
            # A copy and a rename: a running helper (bash reads its script as it goes) keeps its old file.
            cp -a -- "$dir/helpers/${file//\//_}" "$file.rollback" && mv -f -- "$file.rollback" "$file"
        elif [[ -e $file ]]; then
            unit=${file##*/}
            [[ $unit == *.timer ]] && systemctl disable --now "$unit" >/dev/null 2>&1
            rm -f -- "$file"
        fi
    done
    for file in "${HELPER_DROPINS[@]}"; do
        rm -rf --one-file-system -- "/etc/systemd/system/$file"
        [[ -d $dir/helpers/$file ]] && cp -a -- "$dir/helpers/$file" "/etc/systemd/system/$file"
    done
    return 0
}

# The automatic rollback (A7): binaries, server.env, unit settings, root helpers and role memberships of the
# previous release; restart.
# shellcheck disable=SC2329 # called from the EXIT trap
rollback_after_failure() {
    trap - ERR
    set +e
    case $STAGE in
        stopped|swapped) ;;
        *) return 0 ;;
    esac
    printf '\nLa actualizacion fallo; se vuelve a la version anterior...\n' >&2
    systemctl stop "$SERVICE_NAME" >/dev/null 2>&1
    # Whatever the service user still runs (outside the unit's cgroup) is killed before root touches its folders, and the restore of
    # the packages is not refused for it (M1).
    stop_service_user_processes 10 || printf 'AVISO: siguen procesos de %s despues de parar el servicio y de matarlos.\n' "$SERVICE_USER" >&2
    # The flags are set before the first move: a failure between the two moves is restored too.
    if [[ $APP_SWAPPED == true && -d $APP_RUNTIME_DIR.previous ]]; then
        rm -rf --one-file-system -- "$APP_RUNTIME_DIR.failed"
        [[ ! -e $APP_RUNTIME_DIR ]] || mv -T -- "$APP_RUNTIME_DIR" "$APP_RUNTIME_DIR.failed"
        mv -T -- "$APP_RUNTIME_DIR.previous" "$APP_RUNTIME_DIR"
        rm -rf --one-file-system -- "$APP_RUNTIME_DIR.failed"
    fi
    if [[ $WEB_SWAPPED == true && -d $WEB_RUNTIME_DIR.previous ]]; then
        rm -rf --one-file-system -- "$WEB_RUNTIME_DIR.failed"
        [[ ! -e $WEB_RUNTIME_DIR ]] || mv -T -- "$WEB_RUNTIME_DIR" "$WEB_RUNTIME_DIR.failed"
        mv -T -- "$WEB_RUNTIME_DIR.previous" "$WEB_RUNTIME_DIR"
        rm -rf --one-file-system -- "$WEB_RUNTIME_DIR.failed"
    fi
    # server.env and the runtime role's membership, from what was recorded before anything changed.
    rollback_config_and_roles
    # The packages' folders and the rows this update changed (not the databases).
    rollback_packages
    if [[ -n $DROPIN_BACKUP ]]; then
        rm -rf --one-file-system -- "/etc/systemd/system/$SERVICE_NAME.d"
        if [[ -d $DROPIN_BACKUP/dropins ]]; then
            cp -a -- "$DROPIN_BACKUP/dropins" "/etc/systemd/system/$SERVICE_NAME.d"
        fi
        restore_helpers "$DROPIN_BACKUP"
    fi
    systemctl daemon-reload
    if [[ -n $PREVIOUS_SOURCE_COMMIT ]]; then
        git_source checkout --quiet --detach "$PREVIOUS_SOURCE_COMMIT" >/dev/null 2>&1 ||
            printf 'AVISO: %s no se pudo dejar en %s.\n' "$SOURCE_DIR" "$PREVIOUS_SOURCE_COMMIT" >&2
    fi
    systemctl start "$SERVICE_NAME"
    if backend_answers; then
        printf 'La version anterior volvio a arrancar y responde.\n' >&2
    else
        printf 'ERROR: la version anterior tampoco responde. Revisa: sudo journalctl -u bms -n 200 --no-pager\n' >&2
        journalctl -u "$SERVICE_NAME" -n 40 --no-pager >&2
    fi
    print_database_restore_help
}

# Every step of the cleanup is attempted and reported: one that fails (a swapoff that refuses, so that the swap file cannot be
# removed) must not leave the work directory, the rehearsal tree or the plan behind, and under "set -e" it must not end the trap.
# shellcheck disable=SC2329 # called from the EXIT trap
on_update_exit() {
    local code=$?
    trap - EXIT
    set +e
    if (( code != 0 )); then
        rollback_after_failure
    fi
    cleanup_update_swap
    exit_remove() { rm -rf --one-file-system -- "$1" || printf 'AVISO: no se pudo borrar %s: borralo a mano.\n' "$1" >&2; }
    [[ -z $PROVISIONER_PASSFILE ]] || rm -f -- "$PROVISIONER_PASSFILE" || printf 'AVISO: no se pudo borrar el archivo de contrasena del aprovisionador (%s).\n' "$PROVISIONER_PASSFILE" >&2
    [[ -z $CI_WEB_DIR ]] || exit_remove "$CI_WEB_DIR"
    [[ -z $PACKAGE_WORK_DIR ]] || exit_remove "$PACKAGE_WORK_DIR"
    [[ -z $REHEARSE_TREE ]] || exit_remove "$REHEARSE_TREE"
    [[ ! -e $APP_DIR/rehearse-stage ]] || exit_remove "$APP_DIR/rehearse-stage"
    exit_remove "$PACKAGE_PLAN_DIR"
    exit_remove "$PACKAGE_DIST_DIR"
    exit_remove "$PACKAGE_TREE_DIR"
    exit "$code"
}

trap 'printf "Actualizacion interrumpida (linea %s).\n" "$LINENO" >&2' ERR
trap on_update_exit EXIT

# Modo manual: root sincroniza su espejo con GIT_REF; BUILD_SHA es el commit y TRUSTED_DIR el espejo.
sync_root_mirror() {
    # Root sincroniza su espejo con la referencia elegida y todo sale de ahi.
    MIRROR_LIB_FILE=''
    if is_root_private_file "$SCRIPT_DIR/mirror.sh"; then
        MIRROR_LIB_FILE=$(realpath -e -- "$SCRIPT_DIR/mirror.sh")
    elif is_root_private_file /usr/local/lib/bms/mirror.sh; then
        MIRROR_LIB_FILE=$(realpath -e -- /usr/local/lib/bms/mirror.sh)
    fi
    [[ -n $MIRROR_LIB_FILE ]] || die 'No se encontro mirror.sh en un lugar seguro. Descarga update.sh y mirror.sh desde https://raw.githubusercontent.com/alexcalbri/BMS/master/scripts/ubuntu/ a un directorio de root (por ejemplo /root/bms-update) y ejecuta sudo bash /root/bms-update/update.sh.'
    # shellcheck source=mirror.sh
    source "$MIRROR_LIB_FILE"
    printf 'Sincronizando el espejo de root con %s...\n' "$GIT_REF"
    BUILD_SHA=$(sync_mirror "$GIT_REF") || die "No se pudo traer $GIT_REF desde GitHub al espejo $MIRROR_DIR."
    valid_sha "$BUILD_SHA" || die 'No se pudo leer el commit del espejo.'
    # Firma del commit (SIGNING.md), cuando el mirror.sh instalado sabe verificarla. Con una llave instalada, un
    # mirror.sh que no sabe verificar no sirve.
    if [[ -e $ALLOWED_SIGNERS || -L $ALLOWED_SIGNERS ]] && ! declare -F verify_mirror_signature >/dev/null; then
        die "Hay una llave de firma en $ALLOWED_SIGNERS pero $MIRROR_LIB_FILE no sabe verificar firmas: descarga el mirror.sh actual junto a update.sh."
    fi
    if declare -F verify_mirror_signature >/dev/null; then
        MANUAL_VERSION=$(sed -nE 's/^version = "([0-9]+\.[0-9]+\.[0-9]+)"$/\1/p' "$MIRROR_DIR/server/build.gradle.kts" | head -n 1)
        SIGNATURE_STATUS=$(verify_mirror_signature "$BUILD_SHA" "$MANUAL_VERSION") ||
            die "El commit $BUILD_SHA no tiene una firma valida de la llave instalada; no se actualiza."
        printf 'Firma del commit: %s\n' "$SIGNATURE_STATUS"
    fi
    TRUSTED_DIR=$MIRROR_DIR
    readonly TRUSTED_DIR
    [[ -f $TRUSTED_DIR/scripts/ubuntu/migrations.sh && -f $TRUSTED_DIR/scripts/ubuntu/core-update.sh ]] ||
        die 'El espejo no contiene los scripts de BMS.'
}

# Libraries of this release (A1, A5, A6, A4, the rehearsal): from the root-owned tree, like migrations.sh.
load_libraries() {
    local library
    for library in db-roles.sh rehearse.sh migrations.sh nginx-site.sh units.sh dist.sh backup.sh harden-host.sh; do
        [[ -f $TRUSTED_DIR/scripts/ubuntu/$library ]] ||
            die "El arbol $TRUSTED_DIR no tiene scripts/ubuntu/$library: esa referencia es anterior a este update.sh. Usa el update.sh de la misma referencia."
    done
    # shellcheck source=db-roles.sh
    source "$TRUSTED_DIR/scripts/ubuntu/db-roles.sh"
    # shellcheck source=rehearse.sh
    source "$TRUSTED_DIR/scripts/ubuntu/rehearse.sh"
    # shellcheck source=migrations.sh
    source "$TRUSTED_DIR/scripts/ubuntu/migrations.sh"
    # shellcheck source=nginx-site.sh
    source "$TRUSTED_DIR/scripts/ubuntu/nginx-site.sh"
    # shellcheck source=units.sh
    source "$TRUSTED_DIR/scripts/ubuntu/units.sh"
    # shellcheck source=dist.sh
    source "$TRUSTED_DIR/scripts/ubuntu/dist.sh"
    # shellcheck source=backup.sh
    source "$TRUSTED_DIR/scripts/ubuntu/backup.sh"
}

load_db_settings() {
    DB_USER=$(config_value DB_USER)
    DB_URL_VALUE=$(config_value DB_URL)
    CONTROL_DB=${DB_URL_VALUE##*/}
    CONTROL_DB=${CONTROL_DB%%\?*}
    [[ -n $DB_USER ]] || die 'DB_USER no existe en /etc/bms/server.env.'
    bms_valid_role "$DB_USER" || die 'DB_USER invalido en server.env.'
    valid_database_name "$CONTROL_DB" || die 'No se pudo inferir la base central desde DB_URL.'
}

# The swap rule as the rehearsal reports it (creates nothing): PASS, WARN (update.sh would create N MiB) or FAIL (no room).
rehearse_swap_report() {
    local avail_kb verdict
    if ! avail_kb=$(bms_swap_avail_kb "$ROOT_STATE_DIR"); then
        bms_rehearse_say FAIL 'swap' "no se pudo medir el espacio libre de $ROOT_STATE_DIR"
        return 0
    fi
    verdict=$(bms_swap_verdict "$SWAP_MEMINFO_FILE" "$avail_kb")
    bms_rehearse_say "${verdict%%|*}" 'swap' "${verdict#*|}"
}

# BEGIN rehearse-packages (scripts/ubuntu/tests/update_packages_test.sh runs it with a stand-in for the CLI)
# The rehearsal of the packages (CRM_EXTENSION_API.md C0.11): the Core of the release is compiled in a temporary tree and
# PackageRebuildCli compiles every installed package against it, WITHOUT --check, and its result.json goes through the same
# bms_package_results_check as step 1b (jar name, sha256, manifest, tree hash), so phase 1 proves what step 1b will do. It
# stops nothing and writes nothing to the database; what it writes is temporary and documented: the swap file (the rule of
# C0.10, when this machine needs it; removed on exit), /opt/bms/rehearse-tree and rehearse-stage (removed at the end) and the
# root-only work directory. Nothing in it depends on "set -e" (the rehearsal runs in a || context): every step is checked and a
# step that fails is a FAIL line and the end of the compilation, never a rehearsal that goes on without it.
# BMS_REHEARSE_PACKAGES_CLI (the tests): a root-owned executable that stands in for BOTH the Gradle build and the CLI (it is
# called with the CLI's arguments and prints its PASS/FAIL lines); it is honoured only by --rehearse and the rehearsal says,
# as a WARN, that nothing real was rehearsed.

# One line of the CLI's output for the report, or nothing: only "PASS|FAIL paquete <kind>/<id> ..." lines, cleaned of control
# characters and cut to 400 characters; a FAIL counts in the summary. Reads the lines on stdin.
rehearse_relay_package_lines() {
    local line
    while IFS= read -r line || [[ -n $line ]]; do
        bms_ascii_match "$line" '^(PASS|FAIL) paquete (module|extension)/[a-z][a-z0-9_]{0,62}( .*)?$' || continue
        line=$(printf '%s' "$line" | bms_clean_line | LC_ALL=C.UTF-8 cut -c1-400)
        printf '%s\n' "$line"
        [[ $line != FAIL* ]] || BMS_REHEARSE_FAILS=$((BMS_REHEARSE_FAILS + 1))
    done
}

# The last lines of a log, indented (a report line starts with PASS, WARN, INFO or FAIL; these start with spaces), cleaned.
rehearse_log_tail() {
    LC_ALL=C.UTF-8 tail -n "${2:-15}" -- "$1" | bms_clean_log | LC_ALL=C.UTF-8 sed 's/^/        /'
}

# What the rehearsal leaves behind is removed here, at the end of the compilation and whatever happened in it (the work
# directory, the plan and the swap file go with the exit of the script, on_update_exit).
rehearse_packages_cleanup() {
    local path
    for path in "$REHEARSE_TREE" "$APP_DIR/rehearse-stage"; do
        [[ -n $path && -e $path ]] || continue
        rm -rf --one-file-system -- "$path" || bms_rehearse_say WARN 'paquetes' "no se pudo borrar $path: borralo a mano"
    done
    REHEARSE_TREE=''
    return 0
}

# The compilation with the stand-in of the tests. Prints a FAIL and returns 1 when it cannot run; otherwise REHEARSE_CLI_OUT and
# REHEARSE_CLI_STATUS hold what it printed and its status.
# shellcheck disable=SC2329 # called by name from rehearse_packages
rehearse_packages_stand_in() {
    local fake=$1
    [[ $REHEARSE == true ]] || die 'BMS_REHEARSE_PACKAGES_CLI es solo para el ensayo.'
    if ! is_root_private_file "$fake" || [[ ! -x $fake ]]; then
        bms_rehearse_say FAIL 'paquetes' 'BMS_REHEARSE_PACKAGES_CLI debe ser un ejecutable de root que nadie mas pueda escribir'
        return 1
    fi
    REHEARSE_STAGE=$APP_DIR/rehearse-stage
    REHEARSE_CLI_OUT=$PACKAGE_WORK_DIR/cli.out
    env -i PATH=/usr/local/bin:/usr/bin:/bin LC_ALL=C "$fake" --plan "$PACKAGE_PLAN_DIR/plan.json" --out "$REHEARSE_STAGE" \
        --dist "$APP_DIR/rehearse-dist" --mode "$PACKAGE_MODE" > "$REHEARSE_CLI_OUT" 2>/dev/null || REHEARSE_CLI_STATUS=$?
    bms_rehearse_say WARN 'paquetes' 'sustituto de prueba (BMS_REHEARSE_PACKAGES_CLI): no se ensayo el swap, ni Gradle, ni la herramienta real; esto no prueba la recompilacion'
    return 0
}

# The real compilation: the swap rule, the tree of the commit, Gradle, the CLI. Same contract as the stand-in.
# shellcheck disable=SC2329 # called by name from rehearse_packages
rehearse_packages_real() {
    local avail_kb decision action mib status=0 swap_log=$PACKAGE_WORK_DIR/swap.log dist
    # The swap rule: this is where the temporary swap file is made if the machine needs one. The rule is checked first (no room is a
    # FAIL before anything is created) and the creation is checked step by step: without the swap the compilation does not start.
    if ! avail_kb=$(bms_swap_avail_kb "$ROOT_STATE_DIR"); then
        bms_rehearse_say FAIL 'paquetes' "no se pudo medir el espacio libre de $ROOT_STATE_DIR para la regla del swap"
        return 1
    fi
    decision=$(bms_swap_decision "$SWAP_MEMINFO_FILE" "$avail_kb") || decision=error
    read -r action mib <<< "$decision"
    case $action in
        ok|create) ;;
        *) bms_rehearse_say FAIL 'paquetes' 'sin la regla del swap (2xRAM) no se ensaya la compilacion: falta swap y no hay disco libre para crearlo'; return 1 ;;
    esac
    # shellcheck disable=SC2310 # the status is read on purpose
    if ! ensure_update_swap > "$swap_log" 2>&1; then
        bms_rehearse_say FAIL 'paquetes' 'no se pudo preparar el swap temporal (regla 2xRAM): no se ensaya la compilacion sin el, porque Gradle con el servicio y PostgreSQL en marcha agotaria la memoria; ultimas lineas:'
        rehearse_log_tail "$swap_log" 5
        return 1
    fi
    resolve_update_java_home
    if [[ ! -x $UPDATE_JAVA_HOME/bin/java ]]; then bms_rehearse_say FAIL 'paquetes' 'no se encontro Java 21 (openjdk-21-jdk-headless)'; return 1; fi
    if ! is_root_private "$APP_DIR"; then bms_rehearse_say FAIL 'paquetes' "$APP_DIR no es de root: ejecuta update.sh una vez (lo endurece) antes de ensayar la compilacion"; return 1; fi
    BUILD_USER=$(config_value BMS_BUILD_USER)
    BUILD_USER=${BUILD_USER:-$DEFAULT_BUILD_USER}
    if [[ $BUILD_USER == bms ]]; then BUILD_HOME=$APP_HOME_DIR; else BUILD_HOME=$BUILD_HOME_DIR; fi
    if ! valid_build_user "$BUILD_USER" || ! id "$BUILD_USER" >/dev/null 2>&1 || [[ ! -d $BUILD_HOME || -L $BUILD_HOME ]]; then
        bms_rehearse_say FAIL 'paquetes' "no hay usuario de compilacion ($BUILD_USER) con su directorio $BUILD_HOME: update.sh los crea; ejecutalo una vez antes de ensayar la compilacion"
        return 1
    fi
    REHEARSE_TREE=$APP_DIR/rehearse-tree
    BUILD_DIR=$REHEARSE_TREE
    REHEARSE_STAGE=$REHEARSE_TREE/package-stage
    dist=$REHEARSE_TREE/server/build/install/server
    # die inside a subshell ends the subshell only: here a process that does not go away is a FAIL, not the end of the rehearsal.
    if ! ( stop_build_user_processes ) 2>/dev/null; then bms_rehearse_say FAIL 'paquetes' "siguen corriendo procesos de $BUILD_USER; no se compila"; return 1; fi
    if ! rm -rf --one-file-system -- "$REHEARSE_TREE" || ! install -d -m 755 -o "$BUILD_USER" -g "$BUILD_USER" "$REHEARSE_TREE"; then
        bms_rehearse_say FAIL 'paquetes' "no se pudo preparar $REHEARSE_TREE"
        return 1
    fi
    if ! git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" archive "$BUILD_SHA" |
        runuser -u "$BUILD_USER" -- tar -x -C "$REHEARSE_TREE" --no-same-owner; then
        bms_rehearse_say FAIL 'paquetes' 'no se pudo extraer el arbol del commit'
        return 1
    fi
    if [[ ! -f $REHEARSE_TREE/gradlew || ! -f $REHEARSE_TREE/server/build.gradle.kts ]]; then
        bms_rehearse_say FAIL 'paquetes' 'el arbol del commit esta incompleto'
        return 1
    fi
    bms_rehearse_say INFO 'paquetes' 'compilando el Core del commit y despues cada paquete (suele tardar de 15 a 40 minutos)'
    # shellcheck disable=SC2310 # the status is read on purpose
    ( cd "$REHEARSE_TREE" && run_gradle -PserverOnly=true :server:installDist -x test ) > "$PACKAGE_WORK_DIR/gradle.log" 2>&1 || status=$?
    if ! ( stop_build_user_processes ) 2>/dev/null; then bms_rehearse_say FAIL 'paquetes' "siguen corriendo procesos de $BUILD_USER despues de Gradle; no se usa lo compilado"; return 1; fi
    if (( status != 0 )) || [[ ! -x $dist/bin/server ]]; then
        bms_rehearse_say FAIL 'compilacion del servidor' "Gradle fallo (codigo $status) con el commit del ensayo; ultimas lineas:"
        rehearse_log_tail "$PACKAGE_WORK_DIR/gradle.log" 25
        return 1
    fi
    if ! package_cli_present "$dist"; then
        bms_rehearse_say FAIL 'paquetes' "la distribucion del commit no trae PackageRebuildCli (no hay ${PACKAGE_CLI_CLASS##*.} en su lib): update.sh pararia aqui sin cambiar nada"
        return 1
    fi
    REHEARSE_CLI_OUT=$PACKAGE_WORK_DIR/cli.out
    status=0
    run_package_cli "$REHEARSE_STAGE" "$PACKAGE_MODE" > "$REHEARSE_CLI_OUT" 2>&1 || status=$?
    REHEARSE_CLI_STATUS=$status
    if ! ( stop_build_user_processes ) 2>/dev/null; then bms_rehearse_say FAIL 'paquetes' "siguen corriendo procesos de $BUILD_USER despues de la recompilacion; no se usa lo compilado"; return 1; fi
    return 0
}

rehearse_packages() {
    local fake=${BMS_REHEARSE_PACKAGES_CLI:-} problems out kind id version missing=() fails_before run
    local tool absent=() line check_err
    REHEARSE_STAGE=''
    REHEARSE_CLI_OUT=''
    REHEARSE_CLI_STATUS=0
    for tool in jq base64 tr cut head cp sha256sum tail sed grep find dd timeout; do command -v "$tool" >/dev/null 2>&1 || absent+=("$tool"); done
    if (( ${#absent[@]} > 0 )); then
        bms_rehearse_say FAIL 'paquetes' "faltan herramientas para ensayar la recompilacion: ${absent[*]} (sudo apt-get install jq)"
        return 0
    fi
    problems=$(mktemp -p "$ROOT_STATE_DIR" planerr.XXXXXX) || { bms_rehearse_say FAIL 'paquetes' 'no se pudo crear un archivo temporal'; return 0; }
    if ! package_plan_core 2> "$problems"; then
        while IFS= read -r out; do bms_rehearse_say FAIL 'paquetes' "$(bms_package_text "$out")"; done < "$problems"
        rm -f -- "$problems"
        return 0
    fi
    rm -f -- "$problems"
    if (( PACKAGE_COUNT == 0 )); then
        bms_rehearse_say PASS 'paquetes' 'no hay modulos ni extensiones instalados que recompilar'
        return 0
    fi
    bms_rehearse_say INFO 'paquetes' "$PACKAGE_COUNT instalado(s) para recompilar contra el Core $CORE_NEW_VERSION del commit (modo $PACKAGE_MODE)"
    if ! publish_package_plan; then
        bms_rehearse_say FAIL 'paquetes' "no se pudo publicar el plan en $PACKAGE_PLAN_DIR"
        return 0
    fi
    fails_before=$BMS_REHEARSE_FAILS

    if [[ -n $fake ]]; then run=stand_in; else run=real; fi
    if "rehearse_packages_$run" "$fake"; then
        out=$REHEARSE_CLI_OUT
        rehearse_relay_package_lines < "$out"
        # Whatever the output said, every package of the plan must have its own line, and the status must agree.
        while IFS=$'\t' read -r kind id version; do
            [[ -n $kind ]] || continue
            grep -Eq "^(PASS|FAIL) paquete $kind/$id( |$)" "$out" || missing+=("$kind/$id")
        done < <(bms_package_plan_items "$PACKAGE_WORK_DIR/plan.json")
        if (( ${#missing[@]} > 0 )); then
            bms_rehearse_say FAIL 'paquetes' "PackageRebuildCli no informo de: ${missing[*]}"
        fi
        if (( REHEARSE_CLI_STATUS != 0 )) && ! grep -q '^FAIL paquete ' "$out"; then
            if package_cli_class_missing "$out"; then
                bms_rehearse_say FAIL 'paquetes' 'PackageRebuildCli no se pudo cargar (falta su clase en la distribucion); ultimas lineas:'
            else
                bms_rehearse_say FAIL 'paquetes' "PackageRebuildCli termino con el codigo $REHEARSE_CLI_STATUS sin dar un FAIL por paquete; ultimas lineas:"
            fi
            rehearse_log_tail "$out" 10
        fi
        # What step 1b would check of result.json (names, sha256, manifest, tree hash): only when the CLI says all went well (its own
        # FAIL lines were counted above) and, with the stand-in, only when it wrote one.
        if (( REHEARSE_CLI_STATUS == 0 && ${#missing[@]} == 0 )) && { [[ -z $fake ]] || [[ -e $REHEARSE_STAGE/result.json ]]; }; then
            check_err=$PACKAGE_WORK_DIR/check.err
            if ! install -d -m 700 -- "$PACKAGE_WORK_DIR/check"; then
                bms_rehearse_say FAIL 'paquetes' 'no se pudo comprobar result.json (directorio de trabajo)'
            elif ! bms_package_results_check "$REHEARSE_STAGE/result.json" "$PACKAGE_WORK_DIR/plan.json" "$PACKAGE_MODE" "$REHEARSE_STAGE" "$PACKAGE_WORK_DIR/check" 2> "$check_err"; then
                [[ -s $check_err ]] || printf 'result.json no paso la comprobacion\n' > "$check_err"
                while IFS= read -r line; do bms_rehearse_say FAIL 'paquetes' "$(bms_package_text "$line")"; done < <(head -n 40 -- "$check_err")
            fi
        fi
        if [[ -z $fake ]] && (( BMS_REHEARSE_FAILS == fails_before )); then
            bms_rehearse_say PASS 'recompilacion de paquetes' "$PACKAGE_COUNT paquete(s) compilan contra el Core $CORE_NEW_VERSION del commit (modo $PACKAGE_MODE) y su resultado pasa las mismas comprobaciones que update.sh; nada se instalo ni se registro"
        fi
    fi
    rehearse_packages_cleanup
    return 0
}
# END rehearse-packages

# update.sh --rehearse [--ref <rama, etiqueta o commit>]: the PostgreSQL work of the update, rehearsed on the real cluster
# in transactions that are rolled back (rehearse.sh), and the compilation of the installed packages against the Core of the
# commit in a temporary tree (rehearse_packages). Stops nothing, changes nothing in PostgreSQL; what it writes is the root mirror
# of the repository (the same one an update refreshes), and, only while it runs, the temporary swap, the tree and the work
# directory, all removed on exit. Prints PASS, WARN, INFO and FAIL lines (preflight.sh runs it); exits 1 on any FAIL.
rehearse_main() {
    local tool missing=() status=0 ref_default
    for tool in awk sed find sort mktemp realpath runuser git sha256sum python3 psql paste cmp diff flock; do
        command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
    done
    (( ${#missing[@]} == 0 )) || die "Faltan herramientas: ${missing[*]}. No se cambio nada."
    [[ -r $CONFIG_FILE ]] || die "No se encontro $CONFIG_FILE."
    if [[ -n $ARG_REF ]]; then
        GIT_REF=$ARG_REF
    else
        ref_default=$(config_value CORE_UPDATE_REF)
        ask GIT_REF 'Rama, etiqueta o commit contra el que ensayar' "${ref_default:-master}"
        valid_git_ref "$GIT_REF" || die 'Referencia Git invalida.'
    fi
    printf 'Ensayo contra %s (se compilan los paquetes en un arbol temporal; no se detiene el servicio ni se cambia nada en PostgreSQL).\n' "$GIT_REF"
    sync_root_mirror
    load_libraries
    load_db_settings
    # The provisioning role of the real update (server.env, or the default); the rehearsal itself reports what it finds
    # (server owner roles, company databases, a leftover role) as lines, where the update would stop.
    if config_has_key DB_PROVISIONING_USER; then PROVISIONER=$(config_value DB_PROVISIONING_USER); else PROVISIONER=$DEFAULT_PROVISIONER; fi
    if ! valid_role_name "$PROVISIONER" || [[ $PROVISIONER == "$DB_USER" ]]; then
        bms_rehearse_say FAIL 'DB_PROVISIONING_USER' 'no es un nombre de rol valido o es el del runtime'
        printf '\n1 FAIL, 0 WARN\n'
        return 1
    fi
    local db_host db_port
    read -r db_host db_port <<< "$(db_host_port "$(config_value DB_URL)")" || true
    bms_rehearse_run "$CONTROL_DB" "$DB_USER" "$PROVISIONER" "$db_host" "$db_port" || status=$?
    rehearse_swap_report
    rehearse_packages
    (( BMS_REHEARSE_FAILS == 0 )) || status=1
    printf '\n%s FAIL, %s WARN\n' "$BMS_REHEARSE_FAILS" "$BMS_REHEARSE_WARNS"
    return "$status"
}

# The rehearsal needs only server.env, PostgreSQL and the release's tree: no installed server, no service, no build user.
# From here to its exit nothing of the host changes (no harden_app_dir, no build, no stop).
if [[ $REHEARSE == true ]]; then
    rehearse_exit=0
    rehearse_main || rehearse_exit=$?
    exit "$rehearse_exit"
fi

[[ -d $SOURCE_DIR/.git ]] || die "No se encontro el repositorio en $SOURCE_DIR."
[[ -d $APP_RUNTIME_DIR && -x $APP_RUNTIME_DIR/bin/server ]] || die "No se encontro el servidor instalado en $APP_RUNTIME_DIR."
[[ -d $WEB_RUNTIME_DIR ]] || die "No se encontro la webapp instalada en $WEB_RUNTIME_DIR."
[[ -r $CONFIG_FILE ]] || die "No se encontro $CONFIG_FILE."
id bms >/dev/null 2>&1 || die 'No existe el usuario Linux bms.'
systemctl cat "$SERVICE_NAME" >/dev/null 2>&1 || die "No existe $SERVICE_NAME."

harden_app_dir

cd "$SOURCE_DIR"
CURRENT_REF=$(git_source rev-parse --abbrev-ref HEAD) || CURRENT_REF=HEAD
CURRENT_COMMIT=$(git_source rev-parse --short HEAD) || CURRENT_COMMIT=desconocido
PREVIOUS_SOURCE_COMMIT=$(git_source rev-parse HEAD) || PREVIOUS_SOURCE_COMMIT=''
valid_sha "$PREVIOUS_SOURCE_COMMIT" || PREVIOUS_SOURCE_COMMIT=''
# root no se queda con el directorio de trabajo dentro de un arbol que bms puede escribir.
cd /
if [[ $NON_INTERACTIVE == true ]]; then
    GIT_REF=$ARG_COMMIT
    UPDATE_TARGET=$ARG_TARGET
else
    # Tras una actualizacion automatica el repositorio queda en HEAD desacoplado: se sugiere la rama configurada.
    if [[ $CURRENT_REF == HEAD ]]; then
        CURRENT_REF=$(config_value CORE_UPDATE_REF)
        CURRENT_REF=${CURRENT_REF:-master}
    fi
    ask GIT_REF 'Rama, etiqueta o commit para actualizar' "$CURRENT_REF"
    valid_git_ref "$GIT_REF" || die 'Referencia Git invalida.'
    ask UPDATE_TARGET 'Que deseas actualizar? server, webapp o ambos' ambos
    case "$UPDATE_TARGET" in
        server|webapp|ambos) ;;
        *) die 'Opcion invalida. Usa server, webapp o ambos.' ;;
    esac
fi

printf 'Instalacion actual: %s (%s)\n' "$CURRENT_REF" "$CURRENT_COMMIT"
printf 'Destino: %s\n' "$GIT_REF"
if [[ $NON_INTERACTIVE == true ]]; then
    CONFIRM=si
else
    ask CONFIRM "Continuar con build, respaldo y reemplazo de $UPDATE_TARGET? Escribe si" no
fi
[[ $CONFIRM == si ]] || die 'Cancelado sin cambiar archivos.'

if [[ $NON_INTERACTIVE == true ]]; then
    BUILD_SHA=$ARG_COMMIT
else
    sync_root_mirror
fi

load_libraries
load_db_settings

resolve_update_java_home
[[ -x $UPDATE_JAVA_HOME/bin/java ]] || die 'No se encontro Java 21. Instala openjdk-21-jdk-headless o define JAVA_HOME.'

# 0. Everything that can be checked without changing anything, before the build (long before the stop): tools,
# server.env values (generated and validated now, written only after the stop), the release's migration files, the
# company list and the space for the database copy. A failure here leaves the server untouched and running.
require_tools
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    require_release_files
    bms_tenant_databases "$CONTROL_DB" >/dev/null || die 'No se pudo leer la lista de empresas (companies). No se cambio nada.'
    precheck_role_layout
    plan_update_config
    check_update_space
    plan_packages
fi
ensure_update_swap || exit 1
ensure_build_user

# 1. Build and test, from a fresh tree of the root mirror, as the build user. Nothing on the server changes before
# this succeeds.
TARGET_COMMIT=${BUILD_SHA:0:7}
BUILD_DIR=$BUILD_TREE
stop_build_user_processes
rm -rf --one-file-system -- "$BUILD_DIR"
install -d -m 755 -o "$BUILD_USER" -g "$BUILD_USER" "$BUILD_DIR"
git -c core.hooksPath=/dev/null -c core.fsmonitor=false -C "$TRUSTED_DIR" archive "$BUILD_SHA" |
    runuser -u "$BUILD_USER" -- tar -x -C "$BUILD_DIR" --no-same-owner
[[ -f $BUILD_DIR/gradlew && -f $BUILD_DIR/server/build.gradle.kts ]] || die 'El arbol de compilacion esta incompleto.'

cd "$BUILD_DIR"
install -d -m 700 -o root -g root "$BUILD_LOG_DIR"
SERVER_BUILD_LOG="$BUILD_LOG_DIR/server-$TARGET_COMMIT.log"
WEB_BUILD_LOG="$BUILD_LOG_DIR/web-$TARGET_COMMIT.log"

if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    run_gradle -PserverOnly=true :server:test :server:installDist 2>&1 | tee "$SERVER_BUILD_LOG"
    stop_build_user_processes
    [[ -x $BUILD_DIR/server/build/install/server/bin/server ]] || die 'No se genero la distribucion del servidor.'
    # 1a. Root's own copy of the distribution, before any package code runs (A1): the CLI runs from it and step 4 installs it.
    freeze_server_dist
    freeze_release_tree
    # 1b. Every installed package, recompiled against the new Core while the service still runs (CRM_EXTENSION_API.md C0.9).
    build_packages
fi
if [[ $UPDATE_TARGET == webapp || $UPDATE_TARGET == ambos ]]; then
    WEB_DIST=''
    WEB_FROM_CI=${WEB_DIST_FROM_CI:-$(config_value WEB_DIST_FROM_CI)}
    if [[ $WEB_FROM_CI == true ]]; then
        # Conserva el exito o fallo sin que set -e corte el script: si falla se compila.
        if ! fetch_ci_web_dist "$BUILD_SHA"; then
            warn 'no se pudo usar la webapp del CI; se compilara aqui.'
            WEB_DIST=''
            WEB_DIST_ROOT_OWNED=false
        fi
    fi
    if [[ -z $WEB_DIST ]]; then
        # build/js keeps the yarn.lock of the previous build; when kotlin-js-store/yarn.lock changed,
        # kotlinStoreYarnLock fails with "Lock file was changed". It is only a build cache.
        runuser -u "$BUILD_USER" -- rm -rf -- "$BUILD_DIR/build/js"
        run_gradle -PwebOnly=true :app:webApp:jsBrowserDistribution 2>&1 | tee "$WEB_BUILD_LOG"
        stop_build_user_processes
        WEB_DIST="$BUILD_DIR/app/webApp/build/dist/js/productionExecutable"
    fi
    [[ -f $WEB_DIST/index.html && -f $WEB_DIST/webApp.js ]] || die 'No se genero la distribucion web completa.'
fi
cd /

# 2. Backups: databases (pg_dump, before any migration), binaries, web, configuration, root helpers. Root only.
TIMESTAMP=$(date -u +%Y%m%dT%H%M%SZ)
BACKUP_DIR=$BACKUP_ROOT/$TIMESTAMP
install -d -m 700 -o root -g root "$BACKUP_DIR"
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    # Again after the build, which used disk too.
    check_update_space
    if [[ ${BMS_UPDATE_SKIP_DB_DUMP:-} == true ]]; then
        warn 'BMS_UPDATE_SKIP_DB_DUMP=true: se actualiza SIN copia previa de las bases.'
    else
        printf 'Copiando las bases de datos (pg_dump) en %s/db...\n' "$BACKUP_DIR"
        bms_dump_databases "$BACKUP_DIR/db" "$CONTROL_DB" || die 'Fallo la copia de las bases; no se cambio nada.'
    fi
fi
cp -a "$APP_RUNTIME_DIR" "$BACKUP_DIR/app"
cp -a "$WEB_RUNTIME_DIR" "$BACKUP_DIR/web"
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    backup_packages
fi
install -m 600 -o root -g root "$CONFIG_FILE" "$BACKUP_DIR/server.env"
if [[ -d /etc/systemd/system/$SERVICE_NAME.d ]]; then
    cp -a "/etc/systemd/system/$SERVICE_NAME.d" "$BACKUP_DIR/dropins"
fi
backup_helpers "$BACKUP_DIR"
printf '%s\n' "$BUILD_SHA" > "$BACKUP_DIR/source-commit.txt"
[[ -z $PREVIOUS_SOURCE_COMMIT ]] || printf '%s\n' "$PREVIOUS_SOURCE_COMMIT" > "$BACKUP_DIR/previous-commit.txt"

# 2b. Outbound mail of the server (optional, never rolls back; only a real server update, never the rehearsal).
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    prepare_local_mail
fi

# 3. Server: stop, configuration, roles, migrations, helpers, unit settings; from here a failure rolls back.
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    # The health file of the release that is running now: what the new one is compared with (CRM_EXTENSION_API.md C0.12).
    bms_smoke_read_health "$PACKAGE_HEALTH_FILE" "$BACKUP_DIR/package-health.before.json" 2>/dev/null || rm -f -- "$BACKUP_DIR/package-health.before.json"
    systemctl stop "$SERVICE_NAME"
    STAGE=stopped
    DROPIN_BACKUP=$BACKUP_DIR
    # With the service stopped nothing of the service user is legitimate: a detached git gc or a helper that outlived the unit is
    # killed (M1). With packages, capture_package_rows fails the update if some are left.
    stop_service_user_processes 10 || warn "siguen procesos de $SERVICE_USER despues de parar el servicio y de matarlos."
    capture_package_rows
    configure_server_env
    configure_service_writable_paths
    ensure_provisioner_role
    check_provisioner_login
    migrate_role_layout
    apply_control_migrations
    apply_tenant_migrations
    bash "$TRUSTED_DIR/scripts/ubuntu/domains-sync.sh" --install
    bash "$TRUSTED_DIR/scripts/ubuntu/core-update.sh" --install
    bash "$TRUSTED_DIR/scripts/ubuntu/backup.sh" --install
    if [[ -f $TRUSTED_DIR/scripts/ubuntu/mail-relay.sh ]]; then
        bash "$TRUSTED_DIR/scripts/ubuntu/mail-relay.sh" --install || warn 'no se pudo instalar bms-mail.'
    fi
    configure_service_hardening
fi

# 4. New binaries (with the release's migrations, root-owned: MIGRATIONS_ROOT) and web app. The flags are set before
# the first move so a failure between the two moves is restored as well.
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    rm -rf "$APP_RUNTIME_DIR.new"
    install -d -m 755 "$APP_RUNTIME_DIR.new"
    # The frozen copy of step 1a (its digest is checked again), not the build tree: nothing that ran after the freeze can be in it.
    deploy_frozen_dist "$APP_RUNTIME_DIR.new"
    install -d -m 755 "$APP_RUNTIME_DIR.new/migrations"
    bms_release_migrations "$TRUSTED_DIR" "$BUILD_SHA" "$APP_RUNTIME_DIR.new/migrations" ||
        die 'No se pudieron copiar las migraciones de la version a la distribucion.'
    chown -R root:root "$APP_RUNTIME_DIR.new"
    chmod -R a+rX "$APP_RUNTIME_DIR.new"
    chmod -R go-w "$APP_RUNTIME_DIR.new"

    rm -rf "$APP_RUNTIME_DIR.previous"
    APP_SWAPPED=true
    STAGE=swapped
    mv "$APP_RUNTIME_DIR" "$APP_RUNTIME_DIR.previous"
    mv "$APP_RUNTIME_DIR.new" "$APP_RUNTIME_DIR"
fi

if [[ $UPDATE_TARGET == webapp || $UPDATE_TARGET == ambos ]]; then
    rm -rf "$WEB_RUNTIME_DIR.new"
    install -d -m 755 "$WEB_RUNTIME_DIR.new"
    if [[ $WEB_DIST_ROOT_OWNED == true ]]; then
        # Already a checked root copy (fetch_ci_web_dist).
        cp -a -- "$WEB_DIST/." "$WEB_RUNTIME_DIR.new/"
    else
        copy_dist_as_bms "$WEB_DIST" "$WEB_RUNTIME_DIR.new" "$BUILD_USER"
    fi
    chown -R root:root "$WEB_RUNTIME_DIR.new"
    chmod -R a+rX "$WEB_RUNTIME_DIR.new"
    chmod -R go-w "$WEB_RUNTIME_DIR.new"
    rm -rf "$WEB_RUNTIME_DIR.previous"
    WEB_SWAPPED=true
    mv "$WEB_RUNTIME_DIR" "$WEB_RUNTIME_DIR.previous"
    mv "$WEB_RUNTIME_DIR.new" "$WEB_RUNTIME_DIR"
fi

# 4b. The recompiled packages: their jars and their rows (one transaction), with the new binaries already in place.
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    install_packages
fi

# 5. Start and check; a release that does not answer, logs PostgreSQL permission errors or loses database access is
# rolled back (on_update_exit).
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    systemctl daemon-reload
    STARTED_AT=$(date +%s)
    systemctl start "$SERVICE_NAME"
    if ! backend_answers "$STARTED_AT"; then
        systemctl status "$SERVICE_NAME" --no-pager >&2 || true
        journalctl -u "$SERVICE_NAME" -n 80 --no-pager >&2 || true
        die 'La version nueva no paso la comprobacion (HTTP, permisos de PostgreSQL o acceso a las bases).'
    fi
    # M3: what the root helper compares the next request with (it refuses anything that is not a later version).
    printf '%s\n' "$BUILD_SHA" > "$DEPLOYED_FILE.tmp"
    chmod 600 "$DEPLOYED_FILE.tmp"
    mv -f -- "$DEPLOYED_FILE.tmp" "$DEPLOYED_FILE"
fi
STAGE='done'

# 6. The deploy is done: nothing from here can fail the update (L8). Nginx (restores itself on failure) and cleanup.
set +e
trap - ERR
# /opt/bms/source is only a reference copy (the server reads its migrations from the distribution, and nothing between the stop and the
# start uses it): it is refreshed here, with the service already up, so a network hang cannot keep it down. Failing is only a warning.
git_source_fetch || warn "no se pudo actualizar $SOURCE_DIR (fetch)."
git_source checkout --detach "$BUILD_SHA" || warn "no se pudo dejar $SOURCE_DIR en el commit $BUILD_SHA (solo es una copia de referencia)."
configure_nginx || warn 'no se pudo actualizar Nginx; sigue la configuracion anterior.'
rm -rf "$APP_RUNTIME_DIR.previous" "$WEB_RUNTIME_DIR.previous"
cd /
[[ $BUILD_DIR != "$BUILD_TREE" ]] || rm -rf --one-file-system -- "$BUILD_TREE"
prune_old "$BACKUP_ROOT" '20*' "$KEEP_BACKUPS"
# The database copies are the large part: only the last KEEP_DB_DUMPS updates keep theirs.
while IFS= read -r old_dump; do
    rm -rf --one-file-system -- "$old_dump/db"
done < <(find "$BACKUP_ROOT" -mindepth 1 -maxdepth 1 -name '20*' -type d -printf '%f\n' | sort -r | tail -n "+$((KEEP_DB_DUMPS + 1))" | sed "s#^#$BACKUP_ROOT/#")
prune_old "$BUILD_LOG_DIR" '*.log' "$KEEP_LOGS"

# The smoke check of the packages (C0.12): informs, never rolls back and never changes the exit code (nothing after STAGE=done
# can fail the update). The first line of last-update-smoke.txt is the result.
if [[ $UPDATE_TARGET == server || $UPDATE_TARGET == ambos ]]; then
    printf 'Comprobacion de humo de los paquetes (hasta 180 s)...\n'
    bms_smoke_run "$PACKAGE_HEALTH_FILE" "$BACKUP_DIR/package-health.before.json" "$CORE_NEW_VERSION" "$STARTED_AT" 180 5 "$ROOT_STATE_DIR/last-update-smoke.txt" "$TARGET_COMMIT" || true
    if [[ $SMOKE_VERDICT == SOSPECHOSO ]]; then
        printf 'SOSPECHOSO: no hay vuelta atras automatica; decide el dueno. Resultado en %s/last-update-smoke.txt\n' "$ROOT_STATE_DIR" >&2
        restore_packages_help || true
    fi
fi

if [[ $HARDEN_HOST == true ]]; then
    bash "$TRUSTED_DIR/scripts/ubuntu/harden-host.sh" || warn 'harden-host.sh no termino bien; revisa su salida.'
fi

printf 'BMS actualizado (%s) de %s a %s.\n' "$UPDATE_TARGET" "$CURRENT_COMMIT" "$TARGET_COMMIT"
printf 'Respaldo: %s\n' "$BACKUP_DIR"
printf 'Logs: sudo journalctl -u bms -f\n'
if [[ $MAIL_APPLY_RESULT == ready ]]; then
    printf '\nCorreo propio listo. Registros DNS (y PTR) que debe tener el dominio; despues: sudo bms-mail check\n'
    /usr/local/sbin/bms-mail dns || warn 'no se pudieron imprimir los registros; ejecuta sudo bms-mail dns.'
fi
exit 0
