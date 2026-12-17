#!/bin/sh
set -eu
umask 077
mkdir -p certs
if [ -e certs/gateway.key ] || [ -e certs/gateway.crt ]; then echo "Certificate already exists"; exit 1; fi
openssl req -x509 -newkey rsa:3072 -nodes -days 90 -subj '/CN=localhost' -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' -keyout certs/gateway.key -out certs/gateway.crt
