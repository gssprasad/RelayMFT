# Production guide

See also SECURITY-REVIEW.md for testers and RUNBOOK.md for support. IBM-MFT-COMPARISON.md lists what matches IBM MFT and what does not.

## Status

| Area | State |
|---|---|
| Two running copies | Tested with two copies on one database and one file store. One was killed during 3,601 transfers, including one of 300 MB. All arrived once with the correct content. The other copy took over the interrupted routes after about 60 seconds. |
| Speed | 163 files per second on SQL Server in Docker on a Mac: 20,000 files, 10 of them 20 MB, none missing or wrong. 22 minutes of steady load with H2 delivered 83,584 files with stable memory. Test again on your own servers with your own volume. |
| Account security | Lockout after 5 failures, password change and reset, sessions end when an account is disabled or its password changes, sign-ins audited. |
| Monitoring | /health/live, /health/ready, /metrics and alert rules in monitoring. |
| Retention | Set under Settings. Off until you choose the number of days. |
| Platform | Spring Boot 4.1.3, with free support until 31 July 2027. An existing install was upgraded in place with all settings and waiting transfers kept, using the H2 database. |
| Company sign-in | Microsoft Entra ID sign-in is built in. Tested against a simulated Microsoft server, not yet against a real tenant. |
| Live servers | Tested against SQL Server 2022, IBM MQ, RabbitMQ 3.12, ActiveMQ 6.4, SFTP, FTPS and GnuPG. |
| Transfer agents | Set up in the console. Tested with the downloaded program as a separate process: one-time code, own key, folder limits, pause and removal. |
| AI agents | Tested against simulated AI services in both formats. Check each real service with the Test button. The AI service receives names, states and error messages, so check that this is allowed for your data. |
| Restore | A backup of the running SQL Server database was restored into a separate copy in 7 seconds. All record counts matched and saved connections opened. |
| Security scans | Web scan with ZAP as a signed-in administrator: no high or medium findings. Library scan with Grype: no critical findings. These are automated checks, not a penetration test. |
| AKS files | In k8s. Checked against the Kubernetes schemas, not yet run on a cluster. |

## Required before live traffic

1. Plan the next Spring Boot upgrade before 31 July 2027. H2 is held at 2.3.232 because 2.4.240 stops job updates after its first connection closes. Do not raise it without repeating the two-copy crash test. Tomcat is raised to 11.0.30 because 11.0.27, which Spring Boot 4.1.3 brings, has known critical weaknesses. Remove that line from pom.xml once Spring Boot includes 11.0.30 or later.
2. Set up Microsoft Entra sign-in as described below and require MFA with a Conditional Access policy.
3. Run the transfers you need against your own IBM MQ and SQL Server.
4. Run a load test at twice your peak, for at least 8 hours, on SQL Server.
5. Restore a backup into an empty environment. Back up SQL, the file share and MFT_KEY for the same point in time. Without MFT_KEY, saved connections and waiting files cannot be read.
6. Have a security team review and penetration test the client gateway before it faces the internet.
7. Give the database user only the rights it needs after the first start has created the tables.

## Running two copies

Use one database and one shared file store for all copies, the same MFT_KEY, and synchronised clocks. The file store must support hard links: use Azure Files NFS, not SMB. Stop the old version completely before starting a new one. Console sign-ins are shared through the database, so users stay signed in if a copy stops. A route runs on one copy at a time, and its queue listener moves after up to 60 seconds if that copy fails.

## Microsoft Entra sign-in

setup-entra.sh does steps 1 to 4 for you and makes you the first administrator. Install the Azure CLI, run az login, then run it from the folder that holds connections.env, with your console address as the argument. It has not yet been run against a real tenant. To do it by hand in the Azure portal, under Microsoft Entra ID:

1. Add an app registration for this directory only. Add a Web redirect URI: your console address followed by /login/oauth2/code/entra. For a local test use http://localhost:8080/login/oauth2/code/entra and open the console as localhost, not 127.0.0.1.
2. Under App roles, create three roles for users and groups with the values Relay.Admin, Relay.Operator and Relay.Viewer.
3. Under Certificates and secrets, create a client secret. Note its expiry date.
4. Under Enterprise applications, open the app, set Assignment required to Yes, and assign people or groups to the roles.
5. Create a Conditional Access policy that requires MFA for this app.

Then set these for Relay. With Docker Compose, add them to connections.env and restart.

| Setting | Value |
|---|---|
| RELAY_ENTRA_TENANT | Directory (tenant) ID |
| RELAY_ENTRA_CLIENT_ID | Application (client) ID |
| RELAY_ENTRA_CLIENT_SECRET | The client secret value |
| RELAY_PUBLIC_URL | The console address people use, when Relay is behind a proxy or load balancer |
| RELAY_ENTRA_ONLY | true to refuse local console accounts other than admin |
| RELAY_ENTRA_SESSION_HOURS | Hours before people sign in again, 1 to 24. The default is 8. |

A person with several roles gets the highest one. Role changes and removed accounts take effect at the next sign-in, at most the session hours later. Keep the admin password in a vault for emergencies. Gateway clients keep their own local accounts.

## Monitoring

Set RELAY_METRICS_TOKEN to a random value of 16 or more characters. With Docker Compose, add it to connections.env. /metrics stays hidden until it is set. Send the value as a bearer token. See monitoring/prometheus-scrape.yaml and monitoring/relay-alerts.yaml.

## AKS

You need an AKS cluster with the Key Vault add-on, OIDC issuer and workload identity enabled, an ACR attached to the cluster, an Azure SQL database, and a Key Vault. NFS file shares need a private network path from the cluster.

1. Create a managed identity, give it the Key Vault Secrets User role, and add a federated credential for system:serviceaccount:relay:relay.
2. Add these Key Vault secrets: relay-mft-key (32 random bytes in base64), relay-admin-password, relay-db-password, relay-metrics-token, relay-entra-secret, relay-tls-crt and relay-tls-key (PEM, RSA key).
3. Create the database user from aks.env with rights to create tables in that database.
4. Copy k8s/aks.env.example to k8s/aks.env, fill in the names, and run az login.
5. Run k8s/deploy.sh. It shows the subscription and asks before doing anything.

The service uses an internal load balancer: port 443 for web clients, 22 for SFTP clients and 8443 for the console. Expose only ports 443 and 22 to partners, through your firewall or Application Gateway.
