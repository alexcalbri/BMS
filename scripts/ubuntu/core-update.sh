#!/usr/bin/env bash
# Ayudante root que actualiza el core de BMS a pedido del server owner.
# Lo instala install.sh/update.sh con --install como /usr/local/sbin/bms-core-update y lo corre
# bms-core-update.timer cada minuto.
#
# El backend nunca corre como root: solo inserta filas 'pending' en core_update_requests (base central).
# Este ayudante las toma, trae el codigo a un espejo propio de root y ejecuta update.sh desde ese espejo.
# Nunca ejecuta git ni scripts como root dentro de /opt/bms/source (lo puede escribir el usuario
# bms): todo lo que corre como root sale de /var/lib/bms/mirror.
#
# Cada solicitud lleva el commit exacto (40 hex) que aprobo el dueno en la app (target_commit, control V016).
# El ayudante instala ese commit y ningun otro: debe estar en la historia de CORE_UPDATE_REF y declarar la
# version pedida. Si existe la llave de root /usr/local/lib/bms/allowed_signers, ademas exige una firma SSH
# valida del commit o de la etiqueta core-v<version> (SIGNING.md); sin ella queda como "unsigned".
# Lo que escribe el backend en la tabla es entrada no confiable: se valida antes de usarlo.
set -Eeuo pipefail
umask 077
# Locale (scripts/ubuntu/tests/locale_test.sh): with the server's LANG (en_US.UTF-8 and others) bracket ranges such as
# [!-~] or [a-z], sort orders and case conversions do not mean plain ASCII. Everything below runs as in C for ASCII while
# text stays UTF-8 (plain C when C.UTF-8 is missing); the exact ASCII checks also set LC_ALL=C themselves (bms_ascii_match).
if [[ $(LC_ALL=C.UTF-8 locale charmap 2>/dev/null) == UTF-8 ]]; then export LC_ALL=C.UTF-8; else export LC_ALL=C; fi
unset LANGUAGE
# [[ =~ ]] with LC_ALL=C for this one test, whatever the caller's locale: [a-z], [0-9a-f] or [!-~] mean ASCII.
# shellcheck disable=SC2329 # mirror.sh, sourced below, defines the same function
bms_ascii_match() { local LC_ALL=C; [[ $1 =~ $2 ]]; }

readonly CONFIG_FILE=/etc/bms/server.env
readonly STATE_DIR=/var/lib/bms
readonly MIRROR_LIB_DIR=/usr/local/lib/bms
readonly MIRROR_LIB=$MIRROR_LIB_DIR/mirror.sh
readonly MAINTENANCE_LOCK_FILE=/run/bms-maintenance.lock
readonly HELPER_LOCK_FILE=/run/bms-core-update.lock
readonly DEPLOYED_FILE=$STATE_DIR/deployed-commit
readonly MIN_INTERVAL_MINUTES=10
readonly KEEP_LOGS=10
readonly INSTALLED_PATH=/usr/local/sbin/bms-core-update
readonly VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+$'
readonly COMMIT_PATTERN='^[0-9a-f]{40}$'
readonly REF_PATTERN='^[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$'

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die 'Debe ejecutarse como root.'

# Instala este script y sus unidades systemd; lo llaman install.sh y update.sh.
if [[ ${1:-} == --install ]]; then
    umask 022
    install -d -m 700 -o root -g root "$STATE_DIR"
    install -o root -g root -m 755 "${BASH_SOURCE[0]}" "$INSTALLED_PATH"
    # Libreria del espejo: la carga este ayudante desde una ruta de root, no desde el codigo descargado.
    install -d -m 755 -o root -g root "$MIRROR_LIB_DIR"
    install -o root -g root -m 644 "$(dirname -- "${BASH_SOURCE[0]}")/mirror.sh" "$MIRROR_LIB"
    cat > /etc/systemd/system/bms-core-update.service <<'UNIT'
[Unit]
Description=Update the BMS core when the server owner requests it
After=network-online.target postgresql.service
Wants=network-online.target
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bms-core-update
TimeoutStartSec=2h
UNIT
    cat > /etc/systemd/system/bms-core-update.timer <<'UNIT'
[Unit]
Description=Check BMS core update requests every minute
[Timer]
OnBootSec=2min
OnUnitActiveSec=1min
[Install]
WantedBy=timers.target
UNIT
    chmod 644 /etc/systemd/system/bms-core-update.{service,timer}
    systemctl daemon-reload
    systemctl enable --now bms-core-update.timer
    printf 'Ayudante de actualizacion del core instalado.\n'
    exit 0
fi

[[ -r $CONFIG_FILE ]] || die "No se encontro $CONFIG_FILE."
[[ -f $MIRROR_LIB ]] || die "No se encontro $MIRROR_LIB; ejecuta update.sh de nuevo."
# shellcheck source=mirror.sh
source "$MIRROR_LIB"
command -v flock >/dev/null 2>&1 || die 'No se encontro flock (paquete util-linux).'

# Una sola copia del ayudante a la vez.
exec 9>"$HELPER_LOCK_FILE"
flock -n 9 || exit 0

config_value() {
    awk -F= -v key="$1" '$1 == key { sub(/^[^=]*=/, ""); print; exit }' "$CONFIG_FILE"
}

DB_URL=$(config_value DB_URL)
DB_NAME=${DB_URL##*/}
bms_ascii_match "$DB_NAME" '^[a-z][a-z0-9_]{0,62}$' || die 'No se pudo inferir la base central desde DB_URL.'
CORE_UPDATE_REF=$(config_value CORE_UPDATE_REF)
CORE_UPDATE_REF=${CORE_UPDATE_REF:-master}
bms_ascii_match "$CORE_UPDATE_REF" "$REF_PATTERN" && [[ $CORE_UPDATE_REF != *..* && $CORE_UPDATE_REF != *.lock ]] ||
    die 'CORE_UPDATE_REF invalido en server.env.'

central_psql() {
    runuser -u postgres -- psql -X -q -d "$DB_NAME" -v ON_ERROR_STOP=1 "$@"
}

# Verdadero si ninguna instalacion ni actualizacion tiene el lock de mantenimiento.
maintenance_lock_free() {
    ( flock -n 8 ) 8>>"$MAINTENANCE_LOCK_FILE"
}

# Se omite en silencio hasta que las migraciones V010 y V016 (commit fijado) esten aplicadas.
[[ $(central_psql -Atc "SELECT to_regclass('public.core_update_requests') IS NOT NULL") == t ]] || exit 0
[[ $(central_psql -Atc "SELECT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'core_update_requests' AND column_name = 'target_commit')") == t ]] || exit 0

# Recuperacion: una fila 'running' sin proceso de mantenimiento activo quedo interrumpida.
if [[ -n $(central_psql -Atc "SELECT 1 FROM core_update_requests WHERE status = 'running' LIMIT 1") ]] &&
    maintenance_lock_free; then
    central_psql <<'SQL'
UPDATE core_update_requests
SET status = 'error', message = 'Actualizacion interrumpida', finished_at = now()
WHERE status = 'running';
SQL
fi

# Enfriamiento: minimo 10 minutos desde que termino la ultima solicitud; la pendiente espera.
[[ -z $(central_psql -Atc "SELECT 1 FROM core_update_requests WHERE status IN ('done', 'error') AND finished_at > now() - interval '$MIN_INTERVAL_MINUTES minutes' LIMIT 1") ]] || exit 0

PENDING=$(central_psql -At -F '|' -c "SELECT id, target_version, coalesce(target_commit, '') FROM core_update_requests WHERE status = 'pending' ORDER BY id LIMIT 1")
[[ -n $PENDING ]] || exit 0
# Un valor con '|' de mas cae entero en TARGET_COMMIT y no pasa la validacion de abajo.
IFS='|' read -r REQUEST_ID TARGET_VERSION TARGET_COMMIT <<< "$PENDING"
bms_ascii_match "$REQUEST_ID" '^[0-9]+$' || die 'Identificador de solicitud invalido.'

# Si hay otra instalacion o actualizacion en curso, la solicitud sigue pendiente. Desde aqui este ayudante tiene el
# lock de mantenimiento (L9): nadie mas toca el espejo mientras lo sincroniza; update.sh lo hereda
# (BMS_MAINTENANCE_LOCKED=1) en vez de pedirlo otra vez.
exec 8>>"$MAINTENANCE_LOCK_FILE"
flock -n 8 || exit 0

LOG_FILE=/var/log/bms-core-update-$REQUEST_ID.log
FINALIZED=false

# Ultimas 60 lineas del log, sin bytes invalidos ni caracteres de control (salvo salto de linea y tab).
log_tail() {
    [[ -f $LOG_FILE ]] || return 0
    tail -n 60 "$LOG_FILE" | tail -c 8000 | iconv -c -f UTF-8 -t UTF-8 | tr -d '\000-\010\013-\037\177' || true
}

# Los valores siempre viajan como variables de psql, nunca interpolados en el SQL.
finish_request() {
    local status=$1 message=$2 tail_text
    tail_text=$(log_tail)
    central_psql -v id="$REQUEST_ID" -v status="$status" -v message="$message" -v log_tail="$tail_text" \
        -v signature="${SIGNATURE_STATUS:-}" <<'SQL'
UPDATE core_update_requests
SET status = :'status',
    message = NULLIF(:'message', ''),
    log_tail = NULLIF(:'log_tail', ''),
    signature_status = coalesce(NULLIF(:'signature', ''), signature_status),
    finished_at = now()
WHERE id = :'id'::bigint AND status IN ('pending', 'running');
SQL
    FINALIZED=true
}

# Los fallos al registrar el resultado quedan en el journal y en el log de la solicitud.
report_failure() {
    local msg="No se pudo registrar el resultado de la solicitud $REQUEST_ID en la base central"
    printf 'ERROR: %s\n' "$msg" >&2
    [[ ! -f $LOG_FILE ]] || printf '%s ERROR: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$msg" >> "$LOG_FILE"
}

# Conserva solo los ultimos KEEP_LOGS logs de actualizaciones y de compilaciones.
prune_logs() {
    local pattern item
    for pattern in '/var/log/bms-core-update-*.log' '/var/log/bms-update/*.log'; do
        while IFS= read -r item; do
            if [[ -f $item ]]; then
                unlink -- "$item"
            fi
        done < <(compgen -G "$pattern" | xargs -r ls -1t | tail -n "+$((KEEP_LOGS + 1))" || true)
    done
    return 0
}

on_exit() {
    local code=$?
    trap - EXIT ERR
    if [[ $FINALIZED != true ]]; then
        finish_request error 'El ayudante termino de forma inesperada; revisa el log' || report_failure
    fi
    exit "$code"
}
trap on_exit EXIT
trap 'exit 143' TERM INT

fail_request() {
    finish_request error "$1" || report_failure
    exit 1
}

SIGNATURE_STATUS=''
bms_ascii_match "$TARGET_VERSION" "$VERSION_PATTERN" || fail_request 'Version destino invalida.'
[[ -n $TARGET_COMMIT ]] ||
    fail_request 'La solicitud no indica el commit aprobado; vuelve a pedir la actualizacion desde la app.'
bms_ascii_match "$TARGET_COMMIT" "$COMMIT_PATTERN" || fail_request 'Commit destino invalido.'
install -m 600 /dev/null "$LOG_FILE"
FINALIZED=false

printf '%s Solicitud %s: version %s, commit %s, rama %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    "$REQUEST_ID" "$TARGET_VERSION" "$TARGET_COMMIT" "$CORE_UPDATE_REF" >> "$LOG_FILE"
CHECKED_OUT=$(sync_mirror_commit "$CORE_UPDATE_REF" "$TARGET_COMMIT" 2>> "$LOG_FILE") ||
    fail_request "No se pudo traer el commit aprobado desde GitHub, o no esta en la rama $CORE_UPDATE_REF"
[[ $CHECKED_OUT == "$TARGET_COMMIT" ]] || fail_request 'El espejo no quedo en el commit aprobado'
grep -Fxq "version = \"$TARGET_VERSION\"" "$MIRROR_DIR/server/build.gradle.kts" ||
    fail_request "El commit aprobado no corresponde a la version $TARGET_VERSION"
SIGNATURE_STATUS=$(verify_mirror_signature "$TARGET_COMMIT" "$TARGET_VERSION" 2>> "$LOG_FILE") || {
    SIGNATURE_STATUS=''
    fail_request 'El commit aprobado no tiene una firma valida de la llave instalada; no se actualiza'
}
[[ $SIGNATURE_STATUS == verified || $SIGNATURE_STATUS == unsigned ]] || {
    SIGNATURE_STATUS=''
    fail_request 'No se pudo comprobar la firma del commit'
}
printf '%s Firma: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$SIGNATURE_STATUS" >> "$LOG_FILE"

# Ya desplegado: no se vuelve a compilar ni a reiniciar.
DEPLOYED_COMMIT=''
[[ -f $DEPLOYED_FILE && ! -L $DEPLOYED_FILE ]] && DEPLOYED_COMMIT=$(head -c 64 "$DEPLOYED_FILE" | tr -d '[:space:]')
if [[ $DEPLOYED_COMMIT == "$TARGET_COMMIT" ]]; then
    finish_request 'done' 'Ya estaba actualizado' || report_failure
    prune_logs
    exit 0
fi
# Solo hacia adelante: el instalado debe ser antecesor del pedido y la version pedida mayor que la instalada.
mirror_forward_ok_in "$MIRROR_DIR" "$DEPLOYED_COMMIT" "$TARGET_COMMIT" "$TARGET_VERSION" 2>> "$LOG_FILE" ||
    fail_request "La solicitud no es una version posterior a la instalada; desde la app no se vuelve atras (revisa el log)"
# Un Core que sube CoreApiSince no carga los paquetes compilados para el instalado: hay que recompilarlos desde el arbol de la version nueva
# (update.sh --packages-from-release), con el dueno en una terminal y con el ensayo previo (preflight.sh --packages-from-release). Desde la app no.
API_GATE=$(mirror_core_api_gate_in "$MIRROR_DIR" "$TARGET_COMMIT" "$DEPLOYED_COMMIT" "$TARGET_VERSION" 2>> "$LOG_FILE") || fail_request "$API_GATE"

RUNNING_ID=$(central_psql -At -v id="$REQUEST_ID" <<'SQL'
UPDATE core_update_requests
SET status = 'running', started_at = now()
WHERE id = :'id'::bigint AND status = 'pending'
RETURNING id;
SQL
)
[[ $RUNNING_ID == "$REQUEST_ID" ]] || fail_request 'La solicitud ya no estaba pendiente'

printf '%s Actualizando a %s (commit %s)\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$TARGET_VERSION" "$TARGET_COMMIT" >> "$LOG_FILE"
UPDATE_STATUS=0
# update.sh reinicia bms.service; este ayudante es su propia unidad, asi que no se interrumpe.
BMS_MAINTENANCE_LOCKED=1 BMS_TRUSTED_DIR=$MIRROR_DIR bash "$MIRROR_DIR/scripts/ubuntu/update.sh" \
    --non-interactive --commit "$TARGET_COMMIT" --target ambos >> "$LOG_FILE" 2>&1 || UPDATE_STATUS=$?

if (( UPDATE_STATUS == 0 )); then
    # update.sh ya escribio el commit desplegado; se repite por si es una version anterior de update.sh.
    printf '%s\n' "$TARGET_COMMIT" > "$DEPLOYED_FILE"
    finish_request 'done' "Actualizado a $TARGET_VERSION" || report_failure
else
    finish_request error 'Fallo la actualizacion; revisa el log' || report_failure
fi
prune_logs
