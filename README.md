# Relay MFT 2.0 Enterprise Core · Phase 2

## Priority 2 · Receiving files and managing security

1. In Connections, register a queue server and add a location ID for each physical queue.
2. In Routes, choose the queue location as source and a local folder as destination. Choose Listen continuously for JMS or RabbitMQ push delivery. Confirm that Routes shows Listening. Pause the route to disconnect. Calendar and interval routes still poll on schedule. No separate notification service is required. Use a dedicated input queue since other consumers can take messages.
3. Use PLAIN for an ordinary external JMS BytesMessage or TextMessage. Set MftFilename for a safe original name. If omitted Relay generates a name. A message containing a path alone does not fetch the referenced file. Use DECRYPT only for matching Relay encryption.
4. For large transfers use a local folder source with only external MQ destinations and a receiving route from each queue to local folders. Select ENCRYPT and DECRYPT together, or PLAIN at both ends. Use atomic rename or ready markers for finished uploads. See OPERATIONS.md for wire compatibility.
5. Administrators manage TLS in Certificates. Import a trust certificate or a password-protected PKCS#12 client identity, then select its ID on a TLS server connection. The Client gateway tab shows the mounted HTTPS certificate. Replace its files through the deployment and restart. Reconnect listeners after a server certificate change.
6. Keys manages symmetric AES-256-GCM payload encryption independently of TLS. Generating a key activates it globally for new encrypted payloads. Earlier keys remain available for decryption. The original format remains active until the first rotation. Keys cannot be downloaded or deleted in this UI. Preserve the database and MFT_KEY separately. Only rotate with receivers sharing the same key store. This is not PGP or an external KMS.

See [OFFLINE.md](OFFLINE.md) for disconnected builds and [the stability update](OPERATIONS.md#stability-update) for route revisions, ready markers and retries.

See the [operations guide](OPERATIONS.md) for job recovery, rollout and validation.

Open http://127.0.0.1:8080 and sign in as **admin**. The initial password is the value of MFT_ADMIN_PASSWORD in the local .env file. Keep that file private. Back up the key with the database. Losing it makes encrypted payloads unreadable.

## Local deployment

On a fresh install first create .env as described below and run `sh gateway-cert.sh` once. Run these commands from the directory containing this README. The SQL Server Developer configuration is for local development with Microsoft's license accepted. It uses an amd64 container under emulation on Apple silicon. The database has no published host port.

```sh
docker compose -p relaymft -f compose.yaml -f sql.yaml -f gateway.yaml up -d --build
docker compose -p relaymft -f compose.yaml -f sql.yaml -f gateway.yaml ps
docker compose -p relaymft -f compose.yaml -f sql.yaml -f gateway.yaml down
```

The last command stops the stack. Keep the named volume. For an independent H2 installation use compose.yaml alone with the SQL stack stopped and separate data folders. The two databases do not synchronize.

For a fresh checkout only, generate .env once before starting. Never replace an existing key.

```sh
umask 077
test -e .env || printf 'MFT_ADMIN_PASSWORD=%s\nMFT_KEY=%s\nMSSQL_SA_PASSWORD=Db!9%s\nMFT_DB_PASSWORD=Mft!7%s\n' "$(openssl rand -hex 12)" "$(openssl rand -base64 32)" "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" >.env
```

## Administration and client access

The admin console listens on loopback HTTP port 8080. The client portal uses a separate HTTPS connector on https://127.0.0.1:9443 with HTTP Basic authentication. Both run inside the same application. The gateway is a logical access boundary, not a separate DMZ service. Change RELAY_CLIENT_PORT in .env to remap its host port. The sample certificate is self-signed for localhost and expires in 90 days. Use a trusted certificate and matching RSA key in certs/gateway.crt and certs/gateway.key before sharing access. Do not distribute private keys. For a local check use:

```sh
curl --cacert certs/gateway.crt -u clientname https://127.0.0.1:9443/client/state
```

1. Sign in to the admin console. Under Users create a CLIENT with a unique username and password. Viewers can inspect operations, operators manage routes and files, and administrators control accounts and folder mappings.
2. Under Gateway, grant the client an alias such as Reports and a location such as file:acme-reports. Choose DOWNLOAD, UPLOAD or BOTH. Upload-only clients cannot list files. Revoke removes the grant and leaves the underlying files intact. Clients have no visibility into the admin console.
3. Use a dedicated folder per customer. Sharing a location shares its contents. A route can consume uploaded files immediately. Example: accept uploads in file:acme-in, then configure a route from file:acme-in to rabbit:acme.orders.
4. The gateway shows the last 100 successful client operations. Refresh after download. Browser Basic credentials may remain cached until the browser quits. Use a private window on shared systems.

For HTTPS on the admin console add `-f https.yaml` to the Compose commands. Supply certs/server.p12 with the certificate and private key and set RELAY_HTTPS_PASSWORD in .env. Use HTTPS on port 8080 after restarting. Both listeners bind to loopback by default.

## Files and routes

Use Files to open file:inbox, create local folders, upload multiple files, download or copy to a different location and filename. A successful copy retains the original. Audit shows the latest 200 successful operations and the input SHA-256. Local and FTPS writes verify staged bytes before publishing. Existing targets cause failure. Avoid concurrent writers to the same FTPS target because remote rename behavior is server-dependent.

A route has one source and up to 24 destinations. Use file:incoming → file:delivered with PLAIN and a filter such as *.csv. ARCHIVE moves delivered local sources to data/archive/<route>/<unique directory>. REMOVE deletes a delivered source or acknowledges its message. Queue and FTPS sources require REMOVE. Incoming files must be complete before becoming visible. Write a dot-prefixed temporary file and rename after close. Avoid concurrent changes during delivery. File names are limited to 200 characters and must start with a letter, digit, hyphen or underscore. Spaces, periods and parentheses are allowed inside. Hidden and unsupported names are skipped.

An interval of zero uses filesystem events with a one-second recovery scan and a persistent subscription for external MQ sources. Internal queues and FTPS use scheduled checks. Positive intervals run immediately then every specified number of seconds. Inspect individual failures in Jobs and source connection errors in Activity. One active or paused route owns each source.

## Connections

Sign in as an administrator. Open **Connections** and choose **Queue connections → New queue connection** or **FTP connections → New FTP connection**. Give each server a unique lowercase ID, select the protocol and enter host, port and authentication details. Save and use **Test connection**. Select **Add queue** or **Add folder**, give the location an ID, and map it to an existing queue or directory. Test each location. No container restart is needed for GUI changes.

| Example endpoint | Service | Settings |
| --- | --- | --- |
| file:inbox | Local folder | data/files/inbox |
| queue:orders | Internal queue | SQL storage |
| rabbit:finance/orders | RabbitMQ | Virtual host, AMQP port and existing queue |
| active:dispatch/orders | ActiveMQ | AMQP 1.0 listener and JMS queue |
| ibm:payments/orders | IBM MQ | Queue manager, channel, queue, TLS peer and cipher |
| ftp:legacy/inbox | FTP | Passive mode, plaintext credentials and data |
| ftps:partner/inbox | Explicit FTPS | Passive data TLS, MLSD, read-back and rename |
| sftp:secure/inbox | SFTP | Verified host keys and password or SSH private key |

In **New route**, choose the source and the first destination from Locations. Use **Add destination** for each additional endpoint. Select one payload mode and schedule for the route. See [server administration and recovery](OPERATIONS.md#server-directory-and-multiple-destinations). The same location ID may be used on different servers.

External receivers accept binary payloads and JMS text. MftFilename carries the filename. Without it Relay assigns a unique .bin name. General broker consumers can acknowledge after durable SQL staging. Check Jobs for downstream failures. Each external service can have multiple named servers and locations. Use docker service names or host.docker.internal when appropriate.

For encrypted queue transfers use file:orders → queue:orders with ENCRYPT and queue:orders → file:received with DECRYPT. AES-256-GCM uses one deployment key, a random 12-byte nonce followed by ciphertext and a 16-byte tag. PLAIN leaves payload bytes unchanged. Metadata remains visible. The broker receive path allows an extra 28 bytes for the encrypted envelope on DECRYPT routes. Keep files under broker-specific message limits.

## Validation and production limits

The local tests covered SQL Server, browser sign-in, the file APIs, route filters, archival, encrypted internal delivery, collisions and gateway access separation. RabbitMQ and ActiveMQ Classic round trips used disposable brokers on an isolated Docker network with plaintext transport. FTPS was tested with a trusted test certificate. IBM MQ requires a compatible live queue manager for validation. No external production credentials are included.

One copy is enough for development. PRODUCTION.md covers running two or more. Route workers run concurrently with SQL leases. See OPERATIONS.md for delivery guarantees and limits. Disabled console users may retain an existing session until expiry. The development database uses a trusted self-signed certificate and the application owns its dedicated database. Set up least-privilege accounts, monitored backups, credential management, rate limiting, audit retention and approved certificates before any production rollout.

Run the default tests with Java 21 and Maven 3.9 using temporary credentials.

```sh
MFT_KEY="$(openssl rand -base64 32)" MFT_ADMIN_PASSWORD="$(openssl rand -hex 16)" mvn test
```

The broker and FTPS integration tests are opt-in. Use isolated test services only. RELAY_TEST_BROKERS=true exercises relay.test on RabbitMQ and ActiveMQ. RELAY_TEST_FTPS=true exercises an inbox folder. The gateway test in tests/gateway.py targets a disposable instance on ports 18089 and 19443 with QA_PASS set to its admin password. Run from the project root. It creates temporary accounts in that instance.

## Sample client and delivery tracing

The configured local instance uses the sampleclient account on https://127.0.0.1:9443. Credentials, local database contents, deployment certificates and the RabbitMQ connection file are intentionally excluded from the source archive. Download Welcome.txt in Downloads and send it back in Uploads. Use disposable data only. Uploads is write-only and Downloads is read-only.

The sample route runs on arrival from file:sample-in to rabbit:relay.sample.uploads in the relay-sample virtual host. It encrypts the payload with the deployment key and archives the original locally in plaintext. The local Docker test uses AMQP without TLS on host.docker.internal port 5673. Do not reuse this configuration for sensitive files. Before production, require authenticated TLS to the broker, use a secret store, secure or remove local archives, and define retention for files, logs and queued messages.

Delivery waterfall appears in the portal and in the admin Overview and Activity pages. Search the most recent 100 uploads by transaction ID, actor, filename or status. View log shows timestamped events, the input digest, route and delivery outcome. The ID is also the AMQP message ID. Publisher confirmation means RabbitMQ accepted the message. The return route consumes rabbit:relay.sample.uploads in DECRYPT mode and writes to file:sample-out, mapped to Downloads. The RabbitMQ service account needs read permission on that queue. Both legs use the original trace ID. Open Activity → Delivery waterfall → View log to inspect the timestamps.

For a paired encrypted RabbitMQ route, Relay requires the original gateway transaction ID, filename, matching queue and a download grant for the original client. Use a dedicated queue for this workflow. Relay authenticates the AES-GCM payload and compares the plaintext SHA-256 to the upload. It checks the saved bytes again before sending the consumer acknowledgement. An identical destination can satisfy redelivery. Relay preserves conflicting content and quarantines the failed job. Resolve the conflict before replay. The Delivered status means the file was verified in the virtual folder and a consumer acknowledgement was sent. It does not indicate that the client downloaded the file.

The flows and flow_log tables retain transaction history across application restarts. For operations, filter Docker logs by the transaction ID. Inspect Jobs for failed deliveries and verify destination receipts before authorizing a resend. A successful retry leaves the earlier failure in View log. Requests rejected before the upload handler, including oversized HTTP requests and authentication failures, do not create a waterfall record. A failure after the broker confirms, such as a source archive failure, appears separately under route Activity.

## Route calendars and download records

Under Routes select Edit schedule. The sample upload route uses filesystem arrival notifications plus independent five-second checks. Files must be at least two seconds old before pickup. The RabbitMQ receiver continues polling automatically. To restrict pickup to specific times use Scheduled checks only or Cron calendar. Preset intervals are 5, 15, 30 and 60 seconds, with custom positive whole seconds. The scheduler scans approximately once per second. Runs can be delayed by other transfers.

Cron calendar accepts five fields or six with leading seconds, using Spring weekday numbering (0 or 7 is Sunday). Example: `0 */15 8-17 * * MON-FRI` checks every 15 minutes from 08:00 through 17:45 on weekdays. Select an IANA zone such as America/Chicago and optional inclusive start and end dates. The preview shows up to five upcoming checks. A finished calendar is paused. Editing a paused route does not resume it.

After Downloads, the waterfall shows the last successful download response, signed-in client, count, local date and time zone. View log retains the individual requests and response timestamps. DOWNLOADED records a completed server write and flush, not confirmation of a browser save to disk. Older DOWNLOAD_REQUEST records reflect only the request. A transaction-specific link checks the actor, file, destination and content digest. Downloads from the folder listing use the latest matching saved transfer.
