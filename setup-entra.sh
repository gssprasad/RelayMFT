#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
ADDRESS="${1:-http://localhost:8080}"; TARGET="${2:-connections.env}"
command -v az >/dev/null || { echo "Install the Azure CLI first: brew install azure-cli"; exit 1; }
az account show >/dev/null 2>&1 || { echo "Run this first, then start again: az login"; exit 1; }
TENANT=$(az account show --query tenantId -o tsv)
echo "Signed in as:  $(az ad signed-in-user show --query userPrincipalName -o tsv)"
echo "Directory:     $TENANT"
echo "Relay address: $ADDRESS"
echo "This creates an app registration called Relay MFT with three roles, makes you its first Relay admin, and saves its settings in $TARGET."
read -r -p "Type yes to continue: " answer; [ "$answer" = yes ] || exit 1
[ -z "$(az ad app list --display-name 'Relay MFT' --query '[].appId' -o tsv)" ] || { echo "Relay MFT already exists in this directory. Nothing was changed."; exit 1; }
roles=$(mktemp); trap 'rm -f "$roles"' EXIT
new(){ uuidgen | tr 'A-Z' 'a-z'; }
ADMIN=$(new)
cat > "$roles" <<J
[{"allowedMemberTypes":["User"],"displayName":"Relay administrator","description":"Manages users, security and settings","isEnabled":true,"value":"Relay.Admin","id":"$ADMIN"},
{"allowedMemberTypes":["User"],"displayName":"Relay operator","description":"Manages routes and files","isEnabled":true,"value":"Relay.Operator","id":"$(new)"},
{"allowedMemberTypes":["User"],"displayName":"Relay viewer","description":"Views transfers","isEnabled":true,"value":"Relay.Viewer","id":"$(new)"}]
J
CLIENT=$(az ad app create --display-name "Relay MFT" --sign-in-audience AzureADMyOrg --web-redirect-uris "${ADDRESS%/}/login/oauth2/code/entra" --app-roles "@$roles" --query appId -o tsv)
PRINCIPAL=""
for _ in 1 2 3 4 5 6; do PRINCIPAL=$(az ad sp create --id "$CLIENT" --query id -o tsv 2>/dev/null) && [ -n "$PRINCIPAL" ] && break; sleep 5; done
[ -n "$PRINCIPAL" ] || { echo "The app was created but its enterprise application was not. Delete Relay MFT in the portal and run this again."; exit 1; }
az ad sp update --id "$PRINCIPAL" --set appRoleAssignmentRequired=true
ME=$(az ad signed-in-user show --query id -o tsv)
az rest --method POST --url "https://graph.microsoft.com/v1.0/servicePrincipals/$PRINCIPAL/appRoleAssignedTo" --headers "Content-Type=application/json" --body "{\"principalId\":\"$ME\",\"resourceId\":\"$PRINCIPAL\",\"appRoleId\":\"$ADMIN\"}" -o none
umask 077; touch "$TARGET"; chmod 600 "$TARGET"
SECRET=$(az ad app credential reset --id "$CLIENT" --append --display-name "Relay server" --years 1 --query password -o tsv)
{ printf '\nRELAY_ENTRA_TENANT=%s\nRELAY_ENTRA_CLIENT_ID=%s\nRELAY_ENTRA_CLIENT_SECRET=%s\n' "$TENANT" "$CLIENT" "$SECRET"; } >> "$TARGET"
unset SECRET
echo "Done. The secret is saved in $TARGET and was not shown. It expires in one year."
echo "Next: restart Relay, open $ADDRESS and choose Sign in with Microsoft."
echo "For MFA: turn on Security defaults in the Entra admin center, or add a Conditional Access policy for Relay MFT."
