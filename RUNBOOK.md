# Support runbook

## Owners

Fill these in before going live. Relay is not ready for production while any row is empty.

| Role | Name | Contact | Backup person |
|---|---|---|---|
| Service owner, decides priorities and accepts risk | | | |
| Technical owner, updates and fixes | | | |
| On-call, first response | | | |
| Security contact | | | |
| Database administrator | | | |

## How urgent is it

| Level | Example | Suggested first response |
|---|---|---|
| 1 | No files are moving, or data may have leaked | 15 minutes, any time |
| 2 | One partner or route is stopped | 1 hour in working hours |
| 3 | Delays, or a question | Next working day |

## When an alert fires

| Alert | Look at | Do |
|---|---|---|
| RelayDown | Container or pod status and its last log lines | Start it again. Waiting transfers continue on their own. |
| RelayTransfersFailed | Transfers, Jobs | Read the reason. Fix the cause, then choose Retry. |
| A job needs review | Transfers, Jobs | The connection broke while sending. Ask the receiver whether the file arrived before choosing Retry, or it may arrive twice. |
| RelayRouteUnreachable | Transfers, Routes | The reason is shown under the route. Check the remote server, then the connection test. |
| RelayBacklog or RelayWorkersFull | Jobs, sorted by oldest | Look for one slow route. Raise RELAY_WORKERS only if memory allows. |
| RelayStorageLow | Free space on the data folder | Remove old archives, or set a limit under Settings. Never delete files named .relay or .upload while Relay runs. |
| RelayDatabaseSlow | SQL Server load and blocking | Involve the database administrator. |

## A security incident

1. Disable the account under Users. Open sessions end within seconds.
2. Revoke its folders under Gateway, and remove its SSH keys and automation tokens.
3. Download the audit records for the account and dates.
4. Change passwords for any connection it could have used, then call the security contact.

## Restore

Restore the database, the data folder and MFT_KEY from the same point in time. Without the same MFT_KEY, saved connections and waiting files cannot be read.

1. Stop every copy of Relay.
2. Restore the database backup. Put the data folder from the same backup in place.
3. Start one copy. Check /health/ready, then Connections, then Jobs.
4. Files delivered after the backup was taken may be sent again. Tell receivers first.

Practise this every three months. check-relay.command does it against a separate copy on a Mac and prints how long it took.

## Regular work

| When | What |
|---|---|
| Every day | Failed and waiting transfers. Last night's backup finished. |
| Every month | Library scan. Update the base image and libraries. Review administrators and unused accounts. |
| Every three months | Restore practice. Review partner folders, keys and tokens. |
| Before they expire | Certificates, the Microsoft client secret and automation tokens. |
| Before 31 July 2027 | Move to the next Spring Boot version. |
