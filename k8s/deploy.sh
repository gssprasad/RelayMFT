#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
[ -f aks.env ] || { echo "Copy aks.env.example to aks.env and fill it in first."; exit 1; }
set -a; . ./aks.env; set +a
for name in RESOURCE_GROUP AKS_NAME ACR_NAME KEYVAULT_NAME IDENTITY_NAME SQL_SERVER SQL_DATABASE SQL_USER ENTRA_CLIENT_ID PUBLIC_URL IMAGE_TAG; do
  [ -n "${!name:-}" ] || { echo "Set $name in aks.env."; exit 1; }
done
for tool in az kubectl envsubst; do command -v "$tool" >/dev/null || { echo "Install $tool first."; exit 1; }; done
echo "Subscription: $(az account show --query name -o tsv)"
echo "Cluster:      $AKS_NAME in $RESOURCE_GROUP"
read -r -p "Build and deploy Relay $IMAGE_TAG here? Type yes: " answer
[ "$answer" = yes ] || exit 1
for secret in relay-tls-crt relay-tls-key relay-mft-key relay-admin-password relay-db-password relay-metrics-token relay-entra-secret; do
  az keyvault secret show --vault-name "$KEYVAULT_NAME" --name "$secret" --query id -o tsv >/dev/null || { echo "Missing Key Vault secret $secret."; exit 1; }
done
export TENANT_ID=$(az account show --query tenantId -o tsv)
export IDENTITY_CLIENT_ID=$(az identity show -g "$RESOURCE_GROUP" -n "$IDENTITY_NAME" --query clientId -o tsv)
export IMAGE="$(az acr show -n "$ACR_NAME" --query loginServer -o tsv)/relay-mft:$IMAGE_TAG"
az acr build -r "$ACR_NAME" -t "relay-mft:$IMAGE_TAG" --build-arg "PATCHED=$(date +%Y%m%d)" -f ../Dockerfile.prod ..
kube=$(mktemp); trap 'rm -f "$kube"' EXIT
az aks get-credentials -g "$RESOURCE_GROUP" -n "$AKS_NAME" --file "$kube" --overwrite-existing
export KUBECONFIG="$kube"
envsubst '${IDENTITY_CLIENT_ID} ${KEYVAULT_NAME} ${TENANT_ID} ${SQL_SERVER} ${SQL_DATABASE} ${SQL_USER} ${ENTRA_CLIENT_ID} ${PUBLIC_URL} ${IMAGE}' < relay.yaml | kubectl apply -f -
kubectl -n relay rollout status deployment/relay --timeout=10m
kubectl -n relay get service relay
