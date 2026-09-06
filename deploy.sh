#!/usr/bin/env bash
# deploy.sh — build and push the SA Message plugin to the Openfire servers.
#
# Adapted from the sister Openfire-federation project's deploy script, which earned its current
# shape the hard way. Two things it does that a naive script does not:
#
#   1. It never removes the old JAR first. The old rm -> wait -> copy dance regularly fell BETWEEN
#      PluginMonitor scans, which extracts the new JAR but never unloads the plugin — so the old
#      code keeps running while plugins/samessage/plugin.xml on disk shows the new version.
#      Checking that file is therefore NOT evidence of anything. Instead the JAR is copied to a
#      dot-prefixed temp name (invisible to the monitor's *.jar scan) and atomically mv'd over the
#      old one: jar-newer-than-extracted-dir is the reload path that works, and the monitor can
#      never read a half-written archive.
#
#   2. It VERIFIES the reload by looking for a fresh plugin-start line in the container log, and
#      force-touches the JAR once if the monitor missed it anyway.
#
# NOTE: this plugin ships DISABLED. Deploying it to every server is inert — only the server with an
# interface on the mesh should be switched on, from Group Chat -> ATAK Bridge in the admin console.
#
# Usage:
#   chmod +x deploy.sh
#   echo 'mypassword' > .ssh_pass && chmod 600 .ssh_pass
#   ./deploy.sh                       # build + deploy to every server
#   ./deploy.sh --no-build            # redeploy the existing JAR
#   ./deploy.sh --only 192.0.2.1 # just one host (substring match against the SSH target)

set -euo pipefail

# ── Configuration ──────────────────────────────────────────────────────────────
# Each entry is  ssh-target:docker-container
SERVERS=(
    "deploy-user@192.0.2.1:xmpp"
    "deploy-user@192.0.2.2:xmpp"
    "deploy-user@192.0.2.3:xmpp"
    "deploy-user@192.0.2.4:xmpp"
    "deploy-user@192.0.2.5:xmpp"
    "deploy-user@192.0.2.6:xmpp"
    "deploy-user@192.0.2.7:xmpp"
)

# File containing the SSH password (chmod 600). Leave empty to use keys / interactive auth.
SSH_PASS_FILE="${SSH_PASS_FILE:-.ssh_pass}"

OPENFIRE_PLUGIN_DIR="/var/lib/openfire/plugins"   # path INSIDE the container
PLUGIN_NAME="samessage"
JAR="target/${PLUGIN_NAME}.jar"

# The line SAMessageManager logs on every successful start. A start stamped after the JAR swap is
# the only reliable proof the new code is actually running.
START_MARKER="SAMessageBridge started"

# Seconds to wait per attempt for that line. A clean unload+extract+load takes ~10-25s.
VERIFY_WAIT=45
OPENFIRE_LOG="/var/log/openfire/openfire.log"      # lives INSIDE the container, not on the host
# ───────────────────────────────────────────────────────────────────────────────

BUILD=1
ONLY=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-build) BUILD=0; shift ;;
        --only)     ONLY="${2:-}"; shift 2 ;;
        *)          echo "Unknown option: $1"; exit 2 ;;
    esac
done

if [[ ${#SERVERS[@]} -eq 0 ]]; then
    echo "ERROR: No servers configured. Edit the SERVERS array in deploy.sh."
    exit 1
fi

SSH_PREFIX=""
if [[ -n "$SSH_PASS_FILE" && -f "$SSH_PASS_FILE" ]]; then
    if ! command -v sshpass &>/dev/null; then
        echo "ERROR: SSH_PASS_FILE is set but 'sshpass' is not installed."
        echo "       Install it with:  sudo apt install -y sshpass"
        exit 1
    fi
    SSH_PREFIX="sshpass -f $(printf '%q' "$SSH_PASS_FILE")"
    echo "==> Using password file: $SSH_PASS_FILE"
else
    echo "==> No password file found — using SSH keys / interactive auth"
fi

if [[ $BUILD -eq 1 ]]; then
    echo "==> Building plugin..."
    mvn package -q
fi

if [[ ! -f "$JAR" ]]; then
    echo "ERROR: Plugin archive not found at ${JAR}. Run mvn package first."
    exit 1
fi
echo "==> Using JAR: $JAR ($(du -h "$JAR" | cut -f1))"

SSH_OPTS=(-o StrictHostKeyChecking=no -o ConnectTimeout=10)

if [[ -n "$SSH_PASS_FILE" && -f "$SSH_PASS_FILE" ]]; then
    SUDO_PASS_SRC="$SSH_PASS_FILE"
else
    SUDO_PASS_SRC=/dev/null
fi

# Polls inside the container (so every timestamp shares its clock) until the plugin logs a start
# line newer than $3, the pre-deploy container time. If the first wait expires, touches the JAR —
# jar newer than the extracted dir makes PluginMonitor do a proper unload+reload — and waits again.
verify_reload() {
    local ssh_target="$1" container="$2" deploy_ts="$3"
    local remote="
        started_after() {
            last=\$(grep -a '${START_MARKER}' '${OPENFIRE_LOG}' 2>/dev/null | tail -1 \
                    | cut -d' ' -f1-2 | tr -dc '0-9' | cut -c1-14)
            [ -n \"\$last\" ] && [ \"\$last\" -gt '${deploy_ts}' ]
        }
        i=0
        while [ \$i -lt ${VERIFY_WAIT} ]; do
            started_after && { echo '    Plugin reloaded (verified).'; exit 0; }
            sleep 1; i=\$((i+1))
        done
        echo '    Hot-reload missed — touching the JAR to force it…'
        touch '${OPENFIRE_PLUGIN_DIR}/${PLUGIN_NAME}.jar'
        i=0
        while [ \$i -lt ${VERIFY_WAIT} ]; do
            started_after && { echo '    Plugin reloaded after touch (verified).'; exit 0; }
            sleep 1; i=\$((i+1))
        done
        echo '    ERROR: plugin did NOT reload — check ${OPENFIRE_LOG} in the container.'
        exit 1
    "
    $SSH_PREFIX ssh "${SSH_OPTS[@]}" "$ssh_target" \
        "docker exec '$container' sh -c $(printf '%q' "$remote")"
}

FAILED=()
DEPLOYED=0

for entry in "${SERVERS[@]}"; do
    SSH_TARGET="${entry%%:*}"
    CONTAINER="${entry##*:}"

    if [[ -n "$ONLY" && "$SSH_TARGET" != *"$ONLY"* ]]; then
        continue
    fi

    echo ""
    echo "──> Deploying to ${SSH_TARGET} (container: ${CONTAINER})"

    # Docker group membership is lost when a VM is rebuilt from the template; usermod takes effect
    # at the next SSH login, i.e. in time for the docker commands below.
    $SSH_PREFIX ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
        set -e
        if ! id -nG | grep -qw docker; then
            sudo -S -p '' usermod -aG docker \"\$(whoami)\"
            echo '    Added user to docker group.'
        fi
    " < "$SUDO_PASS_SRC"

    # Note the container clock BEFORE the jar lands — any start stamped after this is the new jar.
    DEPLOY_TS=$($SSH_PREFIX ssh "${SSH_OPTS[@]}" "$SSH_TARGET" \
        "docker exec '$CONTAINER' date +%Y%m%d%H%M%S")

    $SSH_PREFIX scp -q "${SSH_OPTS[@]}" "$JAR" "${SSH_TARGET}:/tmp/${PLUGIN_NAME}.jar"

    $SSH_PREFIX ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
        set -e
        docker cp '/tmp/${PLUGIN_NAME}.jar' \
                  '${CONTAINER}:${OPENFIRE_PLUGIN_DIR}/.${PLUGIN_NAME}.jar.tmp'
        docker exec '$CONTAINER' mv -f \
            '${OPENFIRE_PLUGIN_DIR}/.${PLUGIN_NAME}.jar.tmp' \
            '${OPENFIRE_PLUGIN_DIR}/${PLUGIN_NAME}.jar'
        rm -f '/tmp/${PLUGIN_NAME}.jar'
        echo '    New JAR swapped in — waiting for Openfire to reload the plugin…'
    "

    if ! verify_reload "$SSH_TARGET" "$CONTAINER" "$DEPLOY_TS"; then
        FAILED+=("$SSH_TARGET")
    fi
    DEPLOYED=$((DEPLOYED+1))
done

echo ""
if [[ $DEPLOYED -eq 0 ]]; then
    echo "==> Nothing deployed — no server matched '--only ${ONLY}'."
    exit 1
fi
if [[ ${#FAILED[@]} -gt 0 ]]; then
    echo "==> WARNING: plugin reload NOT confirmed on: ${FAILED[*]}"
    echo "    Check ${OPENFIRE_LOG} inside those containers."
    exit 1
fi
echo "==> Done. ${DEPLOYED} server(s) updated (reload verified)."
echo "    The bridge ships disabled: switch it on from Group Chat → ATAK Bridge in the"
echo "    admin console, on the mesh-connected server only."
