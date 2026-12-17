# Relay compared with IBM MQ Managed File Transfer

Based on the IBM MFT features this project set out to match. Tested means automated tests or live servers on 17 December 2026.

| IBM MFT | Relay | State |
|---|---|---|
| File to file, file to message, message to file | Routes between folders, FTP, FTPS, SFTP, IBM MQ, RabbitMQ and ActiveMQ | Tested. Message to message works too. |
| Agents on each machine | Transfer agents over SFTP, set up and watched in the console | Tested. The machine owner limits the folders, like an IBM MFT sandbox. Agents exchange files with Relay, not directly with each other. |
| Protocol bridge to FTP and SFTP | Built in | Tested |
| Monitors on folders and queues | Arrival, interval, calendar, .ready files and unchanged-for time | Tested. No rules on file size or on a file being absent. |
| Scheduled transfers | Intervals and calendars with time zones | Tested |
| fteCreateTransfer from scripts | Script API with tokens | Tested. It starts a saved route, and does not define a one-off transfer. |
| Resume after a failure | From 100 MB, with SHA-256 checks | Tested by stopping one of two copies during a run |
| Transfer log and audit | Database, searchable, CSV export | Tested. Not published to an MQ topic. |
| Split and join messages | Size, delimiter, regular expression, groups | Tested |
| Text conversion and line endings | Built in, including EBCDIC | Tested |
| Calls before and after | HTTPS calls | Tested. No local programs, Ant scripts or JCL. |
| User exits in Java | None | Missing |
| z/OS data sets and IBM i files | None | Missing |
| Security per user and resource | Roles for staff, folder rights for partners | Tested. Staff roles apply to all routes, not to single ones. |
| Central configuration | Web console, roles, Microsoft sign-in | Console tested. Microsoft sign-in only tested against a simulated server. |
| High availability | Two or more copies on one database and file store | Tested with two copies on H2, not yet on SQL Server or a cluster |

Relay also has things IBM MFT does not include by itself: AI agents that explain failures and prepare changes for approval, a partner web portal, an SFTP server for partners, PGP encryption and a browser console.

## Main differences to accept or close

1. Relay is one central hub. IBM MFT moves files directly between agents.
2. Very large numbers of files on one route are handled one after another. Spread heavy work over several routes.
3. IBM provides a supported product with a support contract. Relay needs its own support team.
