# Security review pack

For an independent reviewer or penetration tester. Relay's author and its automated tests cannot replace this review.

## Scope

| Surface | Address | Who can reach it |
|---|---|---|
| Admin console and API | Port 8080, HTTPS in production | Staff, on the internal network only |
| Script API | /automation on the console port | Schedulers with a token |
| Client web gateway | Port 9443, HTTPS | Partners |
| Client SFTP | Port 2222 | Partners, when RELAY_SFTP=true |
| Health and metrics | /health and /metrics on the console port | Monitoring |

Test a separate copy with made-up data. Get written permission from the owner of the hosting account, and follow the cloud provider's testing rules.

## What to test first

1. One partner reaching another partner's files, through the web gateway, SFTP, renames, links and unusual file names.
2. A partner account reaching the console, and an operator or viewer doing administrator actions.
3. Sign-in: lockout, Microsoft sign-in, session handling, password change, SSH keys and automation tokens.
4. Stored secrets: connection passwords, keys and waiting files are encrypted with keys derived from MFT_KEY. Review how that key is stored and replaced.
5. API invocations: administrators can make Relay call HTTPS addresses. Try to reach internal addresses.
6. Uploads: size limits, full disk, many connections and interrupted transfers.

## Checks already automated

- AccessTest calls every address as administrator, operator, viewer, partner and visitor, on both the console and the gateway, and confirms that each gets only what it should. It also confirms that every change needs a request token.
- PartnerSftpTest covers folder permissions, links, dropped uploads, revoked access, SSH keys and lockout.
- EntraTest covers forged, expired and misdirected Microsoft tokens.
- check-relay.command scans the image for known weaknesses and runs the ZAP web scanner.

## Agents

- Transfer agents: the install code is random, works once and lasts 24 hours. It only allows storing one public key. Try to reach another agent's folders, to reuse a code, and to make an agent leave its allow lines with symbolic links.
- AI agents: file names and error messages can hold text written by a partner. Try to use them to steer an agent. The limits do not depend on the model: it can only call read-only lookups and file a suggestion, and a person must approve each one. Check that an agent limited to some routes cannot read others.

## Known limits to judge

| Item | Effect | Possible answer |
|---|---|---|
| Lockout is per account | Someone who knows a username can keep it locked by failing on purpose. This includes admin. | Limit access by network address at the firewall, and use Microsoft sign-in for staff. |
| Internal address check for API calls | The name is looked up once for the check and again for the call, so a hostile DNS server could change the answer. Only administrators can create these calls. | Restrict outgoing traffic from Relay at the network. |
| Gateway sign-in uses a password only | Partners on the web gateway have no second factor. | Use SSH keys over SFTP, allow only partner addresses, or put an identity-aware proxy in front. |
| Files are not scanned for malware | Relay passes on what partners send. | Scan at the destination or add a scanning step before business systems read the files. |
| Audit records can be changed by a database administrator | Audit is not tamper-evident. | Send database audit logs to a system that administrators cannot edit. |
| The database user owns its database | A fault in Relay could change the table structure. | After the first start, reduce it to read, write and execute. Restore ownership only for updates. |
| Files in local folders are not encrypted by Relay | Anyone with disk access can read them. | Use encrypted disks or storage. |

## Finding a reviewer

Ask your company's security team first. If you hire a firm, look for CREST membership or OSCP-certified testers, and ask for a retest after fixes. Share this file, OPERATIONS.md and a test copy with one account per role.
