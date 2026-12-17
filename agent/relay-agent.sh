#!/bin/sh
cd "$(dirname "$0")" || exit 1
exec java -Xmx256m -cp relay-mft.jar -Dloader.main=mft.RelayAgent org.springframework.boot.loader.launch.PropertiesLauncher "${1:-agent.properties}" ${2:+"$2"}
