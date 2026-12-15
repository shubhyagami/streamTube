#!/usr/bin/env bash
cd "$(dirname "$0")"
[ -f streamtube-gui.jar ] || ./build-gui.sh
java -jar streamtube-gui.jar &
