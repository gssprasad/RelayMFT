# Relay MFT 2.0 · Phase 2 operations

## Trace a transfer

Open Jobs and search by filename. Inspect each leg to see its job ID, checkpoint, attempts, input digest and history. The paired client route has two jobs with a shared transaction ID. Their input digests differ because the second leg receives encrypted bytes. Follow the transaction in the waterfall for the client username and download time. A completed return job means the file reached Downloads. A download event records the server response and cannot prove that the client retained the file.

## Recover a job

| Console status | Action |
|---|---|
| Ready or Running | Check route state and worker availability. After an unexpected stop allow the 60-second lease to expire and the scheduler to reclaim work. |
| Retry scheduled | Fix connectivity or storage. The default five attempts use delays of 5, 10, 20 and 40 seconds. Operators and administrators can request an earlier retry. |
| Dead letter | Inspect the cause. For a name collision, preserve the existing file in an authorized location and verify ownership before clearing the path. Retry the original job with a reason. |
| Review receipt | An administrator must reconcile an uncertain external send. Match the transaction or message ID against destination logs. Confirm delivery only with evidence. Authorize a resend only after verifying absence. An empty queue alone proves neither outcome. Leave unresolved cases in review. |
| Missing chunks | No chunk arrived for 60 minutes (relay.chunk-timeout-minutes). The job moves to Dead letter and continues by itself if the sender resends the missing chunks. Otherwise cancel it and send the file again. |
| Cancelled | Closed by an administrator. The source file is kept and the same version is not picked up again by that route. |
| Completed | No replay action. Verify the downstream leg and download separately. |

Record the incident reference in the reason field. Never include secrets. If another operator already acted, refresh before proceeding. A cleanup checkpoint resumes source housekeeping after delivery. Preserve any replacement source file. Avoid creating a second upload as a recovery shortcut.

## Processing and durability

RouteRunner allocates workers across routes and renews SQL claims every 10 seconds. JobStore persists encrypted snapshots and job history. TransferWorker handles delivery and cleanup. ReturnDelivery verifies paired RabbitMQ returns. Generic broker inputs can be acknowledged after staging. A failed paired return can be acknowledged after durable quarantine. Monitor SQL capacity as well as queue depth. Successful jobs clear staged payloads. Protect unresolved snapshots and keep the original key.

Defaults are four workers and five attempts. Set RELAY_WORKERS and RELAY_MAX_ATTEMPTS in the application container environment to override them. Size memory for several copies of each in-flight file. Source connection failures back off separately up to five minutes.

## Change and rollback

1. Stop inbound producers, drain active work, reconcile reviews and pause routes. Record queue depth and outstanding job IDs.
2. Back up SQL, managed folders, configuration and encryption keys together. Protect keys separately. Retain the previous image. Verify a restore in isolation before a production change.
3. Start the new version using README.md. Check the Jobs console and run a uniquely named test file through the client gateway. Compare downloaded bytes and confirm both jobs and the download event.
4. For rollback, isolate incoming traffic and stop workers. Preserve the current database and files. Reconcile messages and external writes since the backup before restoring a matching database and filesystem with the prior image. Older workers cannot recover pending 2.0 jobs. Never run mixed versions against live routes.

## Release checks and boundaries

The Maven suite passed 14 tests with two optional integration tests skipped. Separate SQL Server and RabbitMQ exercises covered restart during broker outage, quarantine and replay, conflicting filenames, duplicate recovery requests and 24 files across two application instances. The local sample client completed an encrypted round trip with byte comparison and download logging. IBM MQ, ActiveMQ and FTPS still require live qualification for this release.

Queue, FTPS and transformed routes resume at job checkpoints. These files are buffered in memory with a 16 MiB limit including encryption overhead at receivers. External systems commit independently. Stable producer IDs improve duplicate detection. There is no global exactly-once guarantee or byte-offset resume.

The local configuration uses SQL Server Developer, loopback HTTP administration, a self-signed gateway certificate and a local RabbitMQ connection without transport TLS. Before production, provision trusted TLS throughout, managed keys, stronger identity controls, monitored retention and alerting. Validate sustained load, failover, disaster recovery and security independently. Two-worker-instance testing alone does not establish high availability.

## Phase 2 · SFTP and large files

1. Use a dedicated SFTP account with a private home directory. Create a child directory such as incoming. The server must support OpenSSH hard links for outbound publication. Relay requires read access for verification, write access to the destination and permission to remove delivered source files. Use exclusive directories with encrypted storage. Producers should atomically rename finished files into the source.
2. Choose Connections → FTP connections → New FTP connection → SFTP. Paste a verified OpenSSH known_hosts entry. For a custom port use [hostname]:port. Enter a password or the private key and its optional passphrase. Save the server and add a location for the child directory.
3. Test SFTP in Connections. This authenticates the SSH session. Verify folder permissions separately with a unique test file. Create a PLAIN route from file:outbox to sftp:secure/incoming or from sftp:secure/incoming to file:received. PLAIN preserves file contents. SSH encrypts the network transport. Use interval or calendar polling for remote sources.
4. Set Stream limit when creating a route. Use 1024 for 1 MiB/s or zero for unlimited. The cap applies per route to copied payload and remote verification reads. SSH overhead and buffering can cause short bursts. Verification adds extra passes. Local PLAIN copies use streaming above 16 MiB or whenever a positive cap is set.
5. Inspect Jobs for transferred bytes, resume offsets and verification history. A hidden .relay-<job ID> entry holds partial data on the destination. Leave it and the original in place during recovery. Relay resumes at the staged length, compares the complete SHA-256 before publication and restarts corrupted content on retry. Source changes can require a new job. Investigate abandoned partial files before manual removal.

The streaming path uses bounded buffers and retains the original source instead of an encrypted SQL payload. The browser, client gateway, message queues, FTPS and AES transformations retain their previous size limits. SFTP is an outbound client connection with multiple saved server profiles. No inbound SSH listener is started.

StreamTest covers a local conflict, throttling and resume. Set RELAY_SFTP_TEST=true only with a disposable SSH account and a writable incoming directory to exercise upload and download with seeded partial files.

## Stability update

Pause a route before choosing Edit route or Delete. Wait for the current worker lease to clear. Retry or cancel open jobs first. Only administrators can cancel. Editing creates a paused revision with a new ID. Resume it after review. Deleting retires the definition, releases its source and retains history. Check external queues before changing paired routes because Relay cannot see every downstream consumer.

For producers writing directly to folders, enable the ready marker option. Close orders.csv and then create orders.csv.ready. The marker is a completion signal and is removed during cleanup. Use an atomic rename when markers are unavailable. Without that producer contract a quiet interval cannot prove a file is complete. The gateway does not create marker files automatically. Use separate drop folders for marker-based senders.

Enable versioned filenames on a folder destination to add a unique identifier before the extension. This preserves previous deliveries. The default still rejects conflicting content. For streaming jobs below 100,000,000 bytes a retry starts from zero. At or above the threshold it uses the partial destination length and checks the final digest. This threshold applies to folder streams only.

A missing RabbitMQ destination detected during passive declaration schedules a 30-second retry without consuming an attempt. Uncertain publishes still need receipt review. On Jobs, filter before using Retry eligible jobs on page. This action includes at most 25 eligible jobs, requires a reason and rolls back if any selection is stale. Review and rejected jobs are excluded.

Invalid RabbitMQ envelopes are stored encrypted in SQL before acknowledgment. Investigate INVALID jobs as retained evidence. Correct and resubmit upstream after reconciliation. Unsupported or oversized JMS binary messages require a writable companion queue named with the .INVALID suffix. Without that queue or permission the JMS transaction rolls back. Broker limits still apply before Relay can read a message. FTPS oversized files stay on the server. Replace them with supported files or use a streaming folder route.

The release test suite covered a seeded partial 2 GiB plus 17 byte local transfer, 100,000,013-byte SFTP uploads and downloads, a real RabbitMQ missing queue, poison-message isolation and an encrypted 16 MiB boundary. These tests do not establish sustained throughput, multi-node safety or IBM MQ compatibility. The FTPS and combined JMS integration suites were skipped.

## Server directory and multiple destinations

**Administration.** Administrators manage server and location records in Connections. Operators can select saved endpoints and run routes without seeing credentials. IDs use lowercase letters, digits, underscores and hyphens, start with a letter or digit and are limited to 32 characters. Server IDs are unique across protocols. Location IDs are unique within a server. Use one ID per physical queue or directory. Relay checks logical route cycles but cannot identify every external alias or broker bridge.

**Credentials.** SQL stores authenticated encrypted server settings using a key derived from MFT_KEY. Back up this key separately. Leave secrets blank on an unchanged profile to preserve them. Supply replacements when changing server details. Audit records show the actor and affected ID. Legacy environment settings are imported once under default-<protocol> when no such profile exists. Existing raw endpoints remain valid. The imported profile takes precedence on subsequent starts. Reserve default- IDs for imports. Protect any remaining environment files. Use HTTPS for administration outside localhost and provision trusted private CA certificates in the Java trust store. Plain FTP exposes the password and contents.

**Testing.** A successful server test verifies session establishment. The location test checks a directory listing, RabbitMQ passive declaration or JMS queue browsing. It cannot establish every write, acknowledgment, rename or delete permission. JMS testing requires browse permissions and provider behavior can include automatic queue creation. Verify a small unique transfer before enabling business data. IBM MQ still needs live qualification.

**Change control.** Referenced locations and server addresses are protected. To change a linked address, add a new location or server, drain and pause the route, edit its destinations, then resume the new revision. Remove old references including gateway mounts before deleting obsolete locations. Remove all child locations before deleting a GUI-created server. Default import profiles are retained for compatibility.

**Delivery.** Each route supports 1–24 distinct destinations sharing one mode, filter and trigger. Relay records one job per destination under the transaction ID. A completed leg stays complete when another leg fails. Search Jobs by transaction ID and inspect each destination. Replay only failed legs. Resolve uncertain sends against external receipts before retrying. Local and remote file cleanup and internal queue removal wait for the final successful leg. External messages can be acknowledged once the delivery jobs are durably staged. Acknowledgment timing varies for paired gateway returns. External commits are independent and cannot be rolled back together.

**Capacity.** For large files use PLAIN and only local or SFTP folders throughout the route. A mixed route with a broker, FTP, FTPS or payload transformation uses the bounded transfer path and retains an encrypted snapshot per pending destination. Budget SQL space accordingly. The Jobs page shows individual destination progress. The client waterfall retains its primary return folder.

**Local verification.** The integration run passed all 28 tests. It included isolated RabbitMQ, ActiveMQ Classic, FTP, explicit FTPS and SFTP servers. One failed leg was replayed without duplicating its successful siblings. The deployed SQL Server instance delivered matching bytes to FTP and SFTP folders with the same location ID on distinct servers. The existing encrypted sample client round trip also passed. The disconnected build passed 21 tests and skipped seven opt-in tests.

## Choosing a workspace

- **Connections → Queue connections** manages broker hosts, authentication and queue location IDs. Add queue maps an existing broker queue to Relay.
- **Connections → FTP connections** manages FTP, FTPS and SFTP servers and folder IDs.
- **Connections → API invocations** lets administrators save and manually send HTTPS GET requests or JSON POST requests up to 65,536 characters. Review the destination and confirm each send. The request runs from the Relay server. Saving never sends it. URLs must omit query strings, embedded credentials and fragments. Changing a URL clears the stored bearer token unless replaced. Redirects are disabled. Internal addresses are screened before sending. Enforce network egress restrictions at deployment as well. The screen reports HTTP status and elapsed time. Response content is discarded. No automatic transfer triggers are attached.
- **Queues** monitors internal SQL backlog and saved broker queues. Check queue reads RabbitMQ ready and consumer counts or checks whether a JMS browser sees messages. The broker check does not consume messages. It may require browse permissions. A dash in the route column means no current route references that location.
- **Routes** creates and schedules transfers. Choose one source and one or more destinations. Expand File filters, cleanup and speed limits for advanced options. Pause before editing or retiring a route.


## Priority 2 MQ streaming

Folder-to-queue routes send one ordinary message per file, up to 16 MiB, unless Relay chunks is selected on the route. Routes created before this setting keep using chunks. With Relay chunks, eligible files above 1 MiB use the Relay v1 chunk protocol with 1 MiB payloads, a RelayChunk marker, transfer identity, sequence, size, and SHA-256 checks. Use compatible Relay receivers on dedicated queues. Generic consumers and IBM MQ Managed File Transfer do not automatically reassemble these frames. Keep queue message limits above the payload plus headers. Browser gateway uploads still use the existing size limit.

Sender progress is saved after broker confirmation for files of at least 100,000,000 bytes. Smaller sends restart from zero. Receiver receipts persist after each part is written to disk. Duplicate and reordered parts are supported. A missing part leaves the job assembling. Inspect Jobs and the sender checkpoint before replay. Protect the plaintext assembly directory on an encrypted volume. Use the same filesystem for assembly and publication because publication uses hard links. Reserve room for the input, assembly and archive. SQL and storage must be recovered together.

The local developer profile ibm-local uses RELAYQM, DEV.APP.SVRCONN and port 1414 inside Docker. The file-parts location uses DEV.QUEUE.1 for encrypted ibm-outbox to ibm-downloads. The incoming location uses DEV.QUEUE.2 for ordinary external messages to ibm-received. These live settings and secrets are excluded from the source archive. Developer transport TLS is disabled. Configure TLS and verify the server identity before production.

The opt-in ChunkTest.realQueue test requires RELAY_TEST_IBM=true and an isolated DEV.QUEUE.3 with no other consumers or data. The initial run used an isolated DEV.QUEUE.1 before subscriptions were deployed. It transferred 2,147,483,665 bytes with a 384 MiB JVM heap and a simulated worker lease loss. The replacement resumed at byte 136,314,880. Both digests matched 1827c370a124f188ab91d247495e6dd61bfecac67df997760f635539eb1cb8c8. This run used H2 metadata and an actual IBM queue manager.

## Route options and notifications

Set these when creating or editing a route. Options that do not apply to the selected source and destination are hidden.

| Option | IBM MFT equivalent | Notes |
|---|---|---|
| If the file already exists | -de error, overwrite | Also offers a unique name for each delivery. |
| After delivery | -sd delete, leave | Leave sends each file version once per route revision. Editing the route sends remaining files again. |
| Split into messages | -qs, -dqdb, -dqdt | By size, literal delimiter or Java regular expression. The delimiter can be removed, or kept at the start or end of each message, like -dqdt, -dqdp and -qi. Up to 9,999 messages in one group and one commit on JMS brokers. |
| Join grouped messages | -sqgi, -sqdt, -sqdb | Up to 16 MiB per group. Uses JMSXGroupID and JMSXGroupSeq plus the last-message flag. |
| Convert as text | -t text, -sce, -dce, -dle | A character that cannot be converted fails the transfer. Text sent to IBM MQ uses a JMS text message. |
| Send without JMS headers | No direct equivalent | Sets the IBM MQ target client to non-JMS. The file name and transaction ID headers are not readable by the receiver. |
| Wait until unchanged | -tr fileSizeSame | Measured in seconds since the last change. |
| Priority | -pr | Orders waiting work. It does not interrupt a running transfer. |
| Notifications | -postdst and similar calls | Sends JSON to a saved POST API invocation. Six attempts, then a failed event is recorded. A slow receiver can get the same notification twice. |

Notification addresses on private networks are blocked unless RELAY_ALLOW_INTERNAL_API=true is set in the application container environment. The default worker count is now 8, with a maximum of 64. Each worker can hold several copies of a 16 MiB file, so size memory before raising RELAY_WORKERS.

IBM MQ servers accept a failover list such as mq1(1414),mq2(1414). The password is optional when a client certificate is selected. Both need testing against your own queue managers.

## Client gateway files

Uploads and downloads stream from disk up to 4 GiB, and downloads can resume. Multipart uploads are written to the container temporary directory first, so keep free space for the largest upload there as well as in the data folder. Full control adds folders, rename and delete, for local folders only. Routes collect files from the top level of a folder unless Include subfolders is selected on the route. FTP and FTPS uploads and downloads stream in the same way.

Route, schedule, user and folder access changes are recorded in Audit.

## Accounts, health and retention

Five failed sign-ins lock an account for 15 minutes. An administrator can reset the password under Users, which also removes the lock. Passwords need 12 or more characters and cannot contain the username. Changing or resetting a password, or disabling an account, ends that account's other sessions. Sign-ins are recorded in Audit.

/health/live reports that the process is running. /health/ready also checks the database, the data folder and free space, set by RELAY_MIN_FREE_MB. /metrics serves Prometheus metrics when RELAY_METRICS_TOKEN is set, and returns 404 otherwise.

Settings controls how long finished transfers, audit records and archived source files are kept. The default keeps everything. Open and failed transfers are never removed. Back up the database before turning on retention.

See PRODUCTION.md before going live or running two copies.

## Subfolders

Include subfolders is available on routes between local folders and SFTP. It keeps the structure, down to 15 levels of subfolder and paths of 200 characters. The file name filter applies to the file name only. Links and names starting with a dot are skipped. Empty source folders stay in place. It cannot be combined with a speed limit. FTP and queue routes use the top level only. On SFTP, Relay creates missing folders at the destination.

## Starting transfers from a script

An administrator creates a token under Setup, Automation, and chooses which routes it can start. The token is shown once. Relay stores only its SHA-256 digest. Each start is recorded in Audit. Routes are identified by their source, so a token keeps working after a route is edited.

Start a route:

    curl -X POST https://relay.example.com/automation/run \
      -H "Authorization: Bearer $RELAY_TOKEN" -H "Content-Type: application/json" \
      -d '{"source":"file:orders"}'

Relay answers 202 and starts the route at its next check, normally within a second or two. 401 means the token is wrong or expired, 403 that it does not cover this route, 404 that no route has this source, and 409 that the route is paused.

Check the result:

    curl -G https://relay.example.com/automation/transfers \
      -H "Authorization: Bearer $RELAY_TOKEN" \
      --data-urlencode "source=file:orders" --data-urlencode "name=po.txt"

The state is WAITING, SENDING, RETRYING, DELIVERED, FAILED, REVIEW or CANCELLED. Up to 200 transfers are returned, newest first. Add since, in milliseconds since 1970, to leave out older ones. A route that is also on a schedule may collect a file before your script starts it, so search by file name or use a time from before you placed the file. These addresses are on the console port and not on the client gateway.

## SFTP access for clients

Set RELAY_SFTP=true, or add -f sftp-server.yaml to the Compose commands, to let clients connect with an SFTP program. It listens on port 2222 inside the container. They use the same CLIENT accounts, virtual folders and permissions as the web gateway.

- Sign in with a password or an SSH key. Administrators add public keys under Setup, Gateway. Ed25519, ECDSA and RSA keys of 2048 bits or more are accepted. Never upload a private key.
- Give clients the server fingerprint shown on that page, so they can confirm they reached the right server. The server key is stored encrypted in the database and is shared by all copies.
- Five wrong passwords lock the account for 15 minutes, for keys as well.
- An upload appears in the folder only after it finishes. If the connection drops, the partial file is discarded. Existing files are never overwritten, and interrupted uploads start again from the beginning.
- With Upload only, clients cannot list or read files. They can rename a file they uploaded in the same session, which many SFTP programs need.
- Only local folders are available. Connections to other FTP or SFTP servers are not passed through.
- Revoking a folder or disabling an account takes effect on the next action, even in an open session.

RELAY_SFTP_MAX_GB sets the largest file, 16 by default. RELAY_SFTP_SESSIONS sets how many sessions one client account can open at once, 20 by default.

## Large files over FTP and FTPS

Plain routes between folders, FTP, FTPS and SFTP stream files of any size, with a SHA-256 check after each copy, and continue from where they stopped for files of 100 MB or more. The FTP server must support MLST, REST and APPE. PGP routes between folders also accept files of any size. They are converted in data/spool first, so keep room there for the largest file. Relay encryption, text conversion and JMS group joining keep the 16 MiB limit, and so do routes that send one file to both folders and queues.

## Audit search and sessions

Audit can be searched by person, action, location, file or SHA-256 and by date. Administrators can download up to 500,000 matching records as CSV. Each download is itself recorded.

Console sign-ins are stored in the database, so a user stays signed in when one copy of Relay stops. Everyone signs in once more after this update.

## Updating on a Mac

Open update-relay.command in the folder above outputs. It tests the new version against your SQL Server and IBM MQ with a temporary database and queue, builds the image, backs up the database and files, and then switches over. If a step fails, the previous version keeps running or is started again. The result is the last line of update-relay.log. Backups contain business files and are kept in backups until you remove them.

## Ask before each transfer

A route can call a saved POST API invocation before it sends a file, like -presrc in IBM MFT. The call receives the file name, size, SHA-256, source and destination. Relay sends the file only after a 2xx answer. Any other answer counts as a failed attempt, and Relay tries again later. After five attempts the transfer needs attention under Jobs.

## IBM MFT file properties

On routes to IBM MQ, Add IBM MFT file properties sets WMQFTETransferId, WMQFTETransferMode, WMQFTEFileName, WMQFTEFileSize, WMQFTEFileIndex and WMQFTESourceAgent. When Relay receives a message that has WMQFTEFileName and no Relay file name, it uses the last part of that name. Test this with your own IBM MFT consumers.

## Transfer agents on other machines

A transfer agent sends files from folders on another machine to Relay and collects files from Relay. It only makes outgoing connections, over SFTP.

First turn on SFTP access. With Docker Compose, add -f sftp-server.yaml. It listens on this computer only until you set RELAY_SFTP_BIND=0.0.0.0, or the address of one network card, in .env. Then open port 2222 in your firewall for the agents.

1. Under Setup, Transfer agents, choose New agent. Give it a name and its folders.
2. Enter the address the other machine uses for Relay. Download the program and the settings file.
3. On that machine, install Java 21 and unzip the program. Put agent.properties in the relay-agent folder and check its allow lines.
4. Run sh start-agent.sh, or start-agent.bat on Windows. On Linux, relay-agent.service shows how to keep it running.

The code in the settings file works once and for 24 hours. The agent then makes its own key, which never leaves the machine. New install code replaces that key when the code is used. Remove stops the agent at once.

The agent only touches folders inside its allow lines, whatever is set in Relay. Change them on the machine itself and restart the agent. Other folder changes, and pausing, reach the agent within a minute. An agent without contact for 3 minutes shows as Offline, on the Overview page and as relay_agents_offline in /metrics.

The agent waits until a file stops changing, checks the size after each copy, and remembers what it sent in its state folder. It reconnects by itself and waits longer after each failure, up to 5 minutes. If it stops in the instant between delivery and recording it, the file can be sent twice. Do not delete or copy the state folder.

An agent can also be set up entirely on its own machine with send and receive lines and a CLIENT account. See agent/agent.properties.example. Such an agent does not appear under Transfer agents.

## AI agents

AI agents answer questions about routes and transfers, explain failures, prepare changes and check for problems on a schedule. Files keep moving if the AI service is down.

1. Under AI agents, Setup, add an AI service: Claude, Azure OpenAI, OpenAI or a local model such as Ollama. Choose Test.
2. Create an agent from a starter or write its job yourself. Tick the AI services people may choose from, and the routes it can see.
3. Under Ask, choose an agent and an AI service from the lists. In Activity, a failed transfer has the button Ask an AI agent why.

- Agents only read. They see route names, locations, file names, sizes, times, states and error messages. This goes to the AI service you choose. File contents, passwords and keys are never sent. Relay removes common password patterns from error messages, but do not put secrets in file names.
- An agent that may suggest changes can ask to retry a transfer, pause, resume or add a route. Nothing happens until an operator or administrator approves it. A new route is added paused. Suggestions expire after 7 days.
- Each AI service has a daily token limit. Set a spending limit with the provider too.
- Keys are stored encrypted with MFT_KEY. Changing the address needs the key again.
- A scheduled check can send an alert through a saved API call.
- Questions and decisions are in the audit trail. Conversations are deleted with transfer history. People see their own conversations and the scheduled checks.
- For a local model on the same computer, use http://host.docker.internal:11434/v1 and a model that supports tools. Small models make more mistakes.

## Database speed

Relay sends plain text to SQL Server in the form its indexes use. Turn on READ_COMMITTED_SNAPSHOT for the database so that screens do not wait for transfers. update-relay.command does this. Azure SQL has it on already. If SQL Server ends a step because of a deadlock, Relay repeats that step.

