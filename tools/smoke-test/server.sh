#!/bin/bash
# Arranca el servidor de desarrollo en runs/smoke-test, sin GUI y con la consola leyendo de una
# FIFO (./console) para poder mandarle comandos. Lo usan common.sh y los tests.
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
GAME="$REPO/runs/smoke-test"
# Checkout cuyo mod se arranca (DIRECTAUTH_SRC permite probar otra versión contra el mismo mundo)
SRC="${DIRECTAUTH_SRC:-$REPO}"
# Run "smokeServer" (DirectAuth + mod de pruebas); las versiones anteriores solo tienen "server"
if grep -q smokeServer "$SRC/build.gradle"; then
  LAUNCH="$SRC/build/moddev/runSmokeServer.sh"
  BUILD="bash gradlew classes testmodClasses createSmokeServerLaunchScript"
else
  LAUNCH="$SRC/build/moddev/runServer.sh"
  BUILD="bash gradlew classes createServerLaunchScript"
fi

[ -f "$LAUNCH" ] || { echo "Missing $LAUNCH: run '$BUILD' in $SRC"; exit 1; }
mkdir -p "$GAME"
if ! grep -q '^eula=true' "$GAME/eula.txt" 2>/dev/null; then
  echo "Read the Minecraft EULA (https://aka.ms/MinecraftEULA) and accept it with:"
  echo "  echo eula=true > '$GAME/eula.txt'"
  exit 1
fi
cp "$HERE/server.properties" "$GAME/server.properties"
# ONLINE_MODE=true: servidor online-mode (los bots entran confirmados por el servidor de sesión
# falso de lib.js, premium())
if [ "$ONLINE_MODE" = true ]; then
  sed -i 's/^online-mode=false$/online-mode=true/' "$GAME/server.properties"
fi

# Mismo comando que el script de ModDevGradle, pero en runs/smoke-test, sin GUI, con una
# propiedad marcadora para encontrar el proceso (pgrep) sin confundirlo con otro runServer/runClient
# y con el servidor de sesión falso de lib.js (premium()) en lugar del de Mojang (authlib necesita
# las dos propiedades; la de servicios sigue apuntando a Mojang)
cmd=$(sed -e "s|cd '$SRC/run'|cd '$GAME'|" \
          -e "s|exec '\([^']*/bin/java\)'|exec '\1' '-Ddirectauth.smoketest=true' '-Dminecraft.api.session.host=http://127.0.0.1:25580' '-Dminecraft.api.services.host=https://api.minecraftservices.com'|" \
          -e "s|RunProgramArgs.txt')\$|RunProgramArgs.txt' --nogui)|" "$LAUNCH")
if [[ "$cmd" != *"cd '$GAME'"* || "$cmd" != *"directauth.smoketest"* || "$cmd" != *"--nogui"* ]]; then
  echo "Unexpected format in $LAUNCH; update server.sh"
  exit 1
fi

rm -f "$HERE/console"
mkfifo "$HERE/console"
# Mantener la FIFO abierta para escritura para que el servidor no reciba EOF en la consola
exec 3<>"$HERE/console"
eval "$cmd" < "$HERE/console"
