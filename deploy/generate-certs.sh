#!/usr/bin/env bash
set -euo pipefail
umask 077

# Generate a private CA and one PKCS#12 client bundle for mTLS.
# Usage: ./deploy/generate-certs.sh [client-cn] [output-dir]

CLIENT_CN="${1:-kid-phone-1}"
OUT_DIR="${2-./certs}"

if [[ ! "$CLIENT_CN" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$ ]]; then
  echo "Error: client-cn must match ^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$." >&2
  exit 2
fi

if [[ -z "$OUT_DIR" ]]; then
  echo "Error: Specify a non-empty output directory." >&2
  exit 2
fi

while [[ "$OUT_DIR" != "/" && "$OUT_DIR" == */ ]]; do
  OUT_DIR="${OUT_DIR%/}"
done

if ! command -v openssl >/dev/null 2>&1; then
  echo "Error: Install openssl before running this script." >&2
  exit 1
fi

if [[ ! -d "$OUT_DIR" ]]; then
  mkdir -p -- "$OUT_DIR"
  chmod 700 -- "$OUT_DIR"
fi

CLIENT_CSR=""
EXT_FILE=""
cleanup() {
  rm -f -- "${CLIENT_CSR:-}" "${EXT_FILE:-}"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

OUT_PREFIX="${OUT_DIR%/}"
CA_KEY="${OUT_PREFIX}/phonemon-ca.key"
CA_CRT="${OUT_PREFIX}/phonemon-ca.crt"

if [[ ( -f "$CA_KEY" && ! -f "$CA_CRT" ) || ( ! -f "$CA_KEY" && -f "$CA_CRT" ) ]]; then
  echo "Error: Only one CA file exists in $OUT_DIR. Restore the missing CA file or specify a new output directory." >&2
  exit 1
fi

if [[ ! -f "$CA_KEY" && ! -f "$CA_CRT" ]]; then
  echo "Creating CA certificate in $OUT_DIR..."
  openssl req -x509 -newkey rsa:4096 -sha256 -days 3650 -nodes \
    -keyout "$CA_KEY" -out "$CA_CRT" \
    -subj "/CN=PhoneMon Client CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign"
  chmod 600 -- "$CA_KEY"
fi

CLIENT_KEY="${OUT_PREFIX}/${CLIENT_CN}.key"
CLIENT_CSR="$(mktemp "${OUT_PREFIX}/${CLIENT_CN}.csr.XXXXXX")"
EXT_FILE="$(mktemp "${OUT_PREFIX}/${CLIENT_CN}.ext.XXXXXX")"
CLIENT_CRT="${OUT_PREFIX}/${CLIENT_CN}.crt"
CLIENT_P12="${OUT_PREFIX}/${CLIENT_CN}.p12"

cat >"$EXT_FILE" <<'EOF'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=clientAuth
EOF

echo "Creating client certificate for CN=$CLIENT_CN..."
openssl req -newkey rsa:2048 -nodes \
  -keyout "$CLIENT_KEY" -out "$CLIENT_CSR" \
  -subj "/CN=${CLIENT_CN}"

openssl x509 -req -in "$CLIENT_CSR" \
  -CA "$CA_CRT" -CAkey "$CA_KEY" -CAcreateserial \
  -out "$CLIENT_CRT" -days 1825 -sha256 \
  -extfile "$EXT_FILE"

chmod 600 -- "$CLIENT_KEY"

echo "Exporting PKCS#12 bundle to $CLIENT_P12..."
echo "Enter an export password when prompted. Enter this password once in PhoneMon."
openssl pkcs12 -export \
  -inkey "$CLIENT_KEY" \
  -in "$CLIENT_CRT" \
  -certfile "$CA_CRT" \
  -out "$CLIENT_P12"

chmod 600 -- "$CLIENT_P12"
echo "Done."
echo "  Reverse proxy CA file: $CA_CRT"
echo "  Phone client bundle:   $CLIENT_P12"
