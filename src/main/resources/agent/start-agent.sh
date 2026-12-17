#!/bin/sh
cd "$(dirname "$0")" || exit 1
exec java -Xmx256m -jar relay-agent.jar "${1:-agent.properties}" ${2:+"$2"}
