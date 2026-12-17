IF OBJECT_ID('dbo.users','U') IS NULL CREATE TABLE dbo.users(USERNAME varchar(50) primary key,PASSWORD varchar(100),ENABLED bit);
IF OBJECT_ID('dbo.authorities','U') IS NULL CREATE TABLE dbo.authorities(USERNAME varchar(50) primary key,AUTHORITY varchar(50));
IF OBJECT_ID('dbo.routes','U') IS NULL CREATE TABLE dbo.routes(ID bigint identity(1,1) primary key,SOURCE nvarchar(512),DEST nvarchar(512),MODE nvarchar(512),SECONDS int,ACTIVE bit default 1,DUE bigint default 0);
IF OBJECT_ID('dbo.events','U') IS NULL CREATE TABLE dbo.events(ID bigint identity(1,1) primary key,STAMP bigint,ROUTE bigint,ITEM nvarchar(512),STATUS nvarchar(512),BYTES bigint);
IF OBJECT_ID('dbo.messages','U') IS NULL CREATE TABLE dbo.messages(ID bigint identity(1,1) primary key,QUEUE nvarchar(512),ITEM nvarchar(512),PAYLOAD varbinary(max));
IF OBJECT_ID('dbo.file_audit','U') IS NULL CREATE TABLE dbo.file_audit(ID bigint identity(1,1) primary key,STAMP bigint,ACTOR nvarchar(64),OPERATION varchar(32),ENDPOINT nvarchar(512),ITEM nvarchar(512),SHA256 varchar(64));
IF COL_LENGTH('dbo.routes','MASK') IS NULL ALTER TABLE dbo.routes ADD MASK varchar(100) NOT NULL DEFAULT '*';
IF COL_LENGTH('dbo.routes','DISPOSITION') IS NULL ALTER TABLE dbo.routes ADD DISPOSITION varchar(20) NOT NULL DEFAULT 'REMOVE';
IF OBJECT_ID('dbo.mounts','U') IS NULL CREATE TABLE dbo.mounts(ID bigint identity(1,1) primary key,ACCOUNT_NAME varchar(50),VIRTUAL_NAME varchar(64),LOCATION varchar(100),PERMISSION varchar(20),UNIQUE(ACCOUNT_NAME,VIRTUAL_NAME));
IF OBJECT_ID('dbo.flows','U') IS NULL CREATE TABLE flows (TRACE_ID varchar(36) PRIMARY KEY, ACTOR varchar(50), ITEM nvarchar(255), LOCATION varchar(100), LABEL_NAME varchar(64), DIGEST varchar(64), ROUTE_ID bigint, SERVICE varchar(20), RECEIVED bigint, VERIFIED bigint, DISPATCHED bigint, CONFIRMED bigint, PROBLEM varchar(180));
IF OBJECT_ID('dbo.flow_log','U') IS NULL CREATE TABLE dbo.flow_log(ID bigint identity(1,1) primary key, TRACE_ID varchar(36), STAMP bigint, STAGE varchar(32), DETAIL varchar(250));
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='flow_trace_idx' AND object_id=OBJECT_ID('dbo.flow_log')) CREATE INDEX flow_trace_idx ON dbo.flow_log(trace_id,id);
IF COL_LENGTH('dbo.routes','WATCH_ARRIVALS') IS NULL ALTER TABLE dbo.routes ADD WATCH_ARRIVALS bit NOT NULL DEFAULT 0;
IF COL_LENGTH('dbo.routes','CRON_EXPR') IS NULL ALTER TABLE dbo.routes ADD CRON_EXPR varchar(160) NULL;
IF COL_LENGTH('dbo.routes','ZONE_ID') IS NULL ALTER TABLE dbo.routes ADD ZONE_ID varchar(80) NULL;
IF COL_LENGTH('dbo.routes','START_ON') IS NULL ALTER TABLE dbo.routes ADD START_ON varchar(10) NULL;
IF COL_LENGTH('dbo.routes','END_ON') IS NULL ALTER TABLE dbo.routes ADD END_ON varchar(10) NULL;
IF OBJECT_ID('dbo.transfer_jobs','U') IS NULL CREATE TABLE dbo.transfer_jobs(JOB_ID varchar(36) primary key,ROUTE_ID bigint not null references routes(id),
 TRACE_ID varchar(36) not null,ITEM nvarchar(255) not null,DEDUP_KEY varchar(64) not null unique,
 SOURCE_REF nvarchar(512),DIGEST varchar(64) not null,INPUT_BYTES bigint not null,
 STATE varchar(16) not null,PHASE varchar(20) not null,ATTEMPTS int not null default 0,
 NEXT_TRY bigint not null,CREATED_AT bigint not null,UPDATED_AT bigint not null,
 FAULT varchar(200),SNAPSHOT_DATA varbinary(max),OUTPUT_IV varbinary(12),KIND varchar(16) not null,
 constraint valid_job_state check (STATE in ('READY','RUNNING','RETRY','DEAD','REVIEW','DONE')));
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_job_due') CREATE INDEX relay_job_due ON transfer_jobs(route_id,state,next_try);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_job_trace') CREATE INDEX relay_job_trace ON transfer_jobs(trace_id);
IF OBJECT_ID('dbo.job_history','U') IS NULL CREATE TABLE dbo.job_history(ID bigint identity(1,1) primary key,JOB_ID varchar(36) not null references transfer_jobs(job_id),STAMP bigint not null,ACTION_NAME varchar(36) not null,ACTOR varchar(64) not null,DETAIL nvarchar(300) not null);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_history_job') CREATE INDEX relay_history_job ON job_history(job_id,id);
IF COL_LENGTH('dbo.routes','LEASE_ID') IS NULL ALTER TABLE dbo.routes ADD LEASE_ID varchar(36);
IF COL_LENGTH('dbo.routes','LEASE_UNTIL') IS NULL ALTER TABLE dbo.routes ADD LEASE_UNTIL bigint not null default 0;
IF COL_LENGTH('dbo.routes','FAULT_COUNT') IS NULL ALTER TABLE dbo.routes ADD FAULT_COUNT int not null default 0;
IF COL_LENGTH('dbo.routes','BLOCKED_UNTIL') IS NULL ALTER TABLE dbo.routes ADD BLOCKED_UNTIL bigint not null default 0;
IF COL_LENGTH('dbo.routes','LAST_FAULT') IS NULL ALTER TABLE dbo.routes ADD LAST_FAULT varchar(180);

IF COL_LENGTH('dbo.routes','RATE_KIB') IS NULL ALTER TABLE dbo.routes ADD RATE_KIB bigint not null default 0;

IF COL_LENGTH('dbo.transfer_jobs','STREAM_BYTES') IS NULL ALTER TABLE dbo.transfer_jobs ADD STREAM_BYTES bigint not null default 0;
IF COL_LENGTH('dbo.routes','RETIRED') IS NULL ALTER TABLE dbo.routes ADD RETIRED bit not null default 0;
IF COL_LENGTH('dbo.routes','MARKER_REQUIRED') IS NULL ALTER TABLE dbo.routes ADD MARKER_REQUIRED bit not null default 0;
IF COL_LENGTH('dbo.routes','VERSION_FILES') IS NULL ALTER TABLE dbo.routes ADD VERSION_FILES bit not null default 0;
IF COL_LENGTH('dbo.flows','OUTPUT_ITEM') IS NULL ALTER TABLE dbo.flows ADD OUTPUT_ITEM nvarchar(255);
IF COL_LENGTH('dbo.flows','RECEIVER_ID') IS NULL ALTER TABLE dbo.flows ADD RECEIVER_ID bigint;
IF OBJECT_ID('dbo.relay_servers','U') IS NULL CREATE TABLE dbo.relay_servers(server_id varchar(32) primary key,protocol varchar(12) not null,config_data varbinary(max) not null);
IF OBJECT_ID('dbo.relay_locations','U') IS NULL CREATE TABLE dbo.relay_locations(server_id varchar(32) references relay_servers(server_id),location_id varchar(32),address_name nvarchar(255) not null,primary key(server_id,location_id),unique(server_id,address_name));
IF COL_LENGTH('dbo.routes','TARGETS') IS NULL ALTER TABLE dbo.routes ADD TARGETS nvarchar(3500);
IF COL_LENGTH('dbo.transfer_jobs','DELIVERY_TO') IS NULL ALTER TABLE dbo.transfer_jobs ADD DELIVERY_TO nvarchar(160);
IF COL_LENGTH('dbo.transfer_jobs','GROUP_ID') IS NULL ALTER TABLE dbo.transfer_jobs ADD GROUP_ID varchar(36);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_delivery_group') CREATE INDEX relay_delivery_group on transfer_jobs(group_id,state);
IF OBJECT_ID('dbo.api_calls','U') IS NULL CREATE TABLE dbo.api_calls(call_id varchar(32) primary key, settings_data varbinary(max) not null);
IF OBJECT_ID('dbo.chunk_receipts','U') IS NULL CREATE TABLE dbo.chunk_receipts(group_id varchar(36),part_no int,part_hash varchar(64) not null,primary key(group_id,part_no));
IF OBJECT_ID('dbo.cert_store','U') IS NULL CREATE TABLE dbo.cert_store(cert_id varchar(32) primary key,category varchar(16) not null,cert_data varbinary(max) not null);

IF OBJECT_ID('dbo.payload_keys','U') IS NULL CREATE TABLE dbo.payload_keys(key_no bigint identity(1,1) primary key,label varchar(32) unique not null,created_ms bigint not null,sealed varbinary(max) not null);

IF OBJECT_ID('dbo.pgp_keys','U') IS NULL CREATE TABLE dbo.pgp_keys(key_id varchar(32) primary key,kind varchar(8) not null,fingerprint varchar(128) not null,created_ms bigint not null,sealed varbinary(max) not null);
IF COL_LENGTH('dbo.routes','RELAY_CHUNKS') IS NULL ALTER TABLE dbo.routes ADD RELAY_CHUNKS bit not null default 1;
IF COL_LENGTH('dbo.routes','OPTIONS_DATA') IS NULL ALTER TABLE dbo.routes ADD OPTIONS_DATA nvarchar(2000);
IF COL_LENGTH('dbo.routes','PRIORITY') IS NULL ALTER TABLE dbo.routes ADD PRIORITY int not null default 0;
IF OBJECT_ID('dbo.group_parts','U') IS NULL CREATE TABLE dbo.group_parts(group_id varchar(36),seq int,message_id nvarchar(512),is_last bit not null,sealed varbinary(max),primary key(group_id,seq));
IF OBJECT_ID('dbo.notices','U') IS NULL CREATE TABLE dbo.notices(id bigint identity(1,1) primary key,call_id varchar(32) not null,route_id bigint not null,body nvarchar(4000) not null,attempts int not null,next_try bigint not null);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_job_item') CREATE INDEX relay_job_item ON transfer_jobs(route_id,item);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_job_updated') CREATE INDEX relay_job_updated ON transfer_jobs(updated_at);
IF OBJECT_ID('dbo.login_failures','U') IS NULL CREATE TABLE dbo.login_failures(username varchar(50) primary key,failures int not null,first_at bigint not null,locked_until bigint not null);
IF OBJECT_ID('dbo.relay_settings','U') IS NULL CREATE TABLE dbo.relay_settings(setting_key varchar(40) primary key,setting_value bigint not null);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_event_stamp') CREATE INDEX relay_event_stamp ON events(stamp);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_flow_received') CREATE INDEX relay_flow_received ON flows(received);

IF OBJECT_ID('dbo.automation_tokens','U') IS NULL CREATE TABLE dbo.automation_tokens(token_id varchar(32) primary key,digest varchar(64) not null unique,sources varchar(2000),created_ms bigint not null,expires_ms bigint not null,used_ms bigint);
IF OBJECT_ID('dbo.ssh_host','U') IS NULL CREATE TABLE dbo.ssh_host(key_id varchar(16) primary key,sealed varbinary(max) not null);
IF OBJECT_ID('dbo.client_keys','U') IS NULL CREATE TABLE dbo.client_keys(key_no bigint identity(1,1) primary key,account_name varchar(50) not null,label_name varchar(64) not null,key_type varchar(40) not null,fingerprint varchar(128) not null,created_ms bigint not null,unique(account_name,fingerprint));
IF OBJECT_ID('dbo.SPRING_SESSION','U') IS NULL CREATE TABLE dbo.SPRING_SESSION(PRIMARY_ID char(36) not null primary key,SESSION_ID char(36) not null unique,CREATION_TIME bigint not null,LAST_ACCESS_TIME bigint not null,MAX_INACTIVE_INTERVAL int not null,EXPIRY_TIME bigint not null,PRINCIPAL_NAME nvarchar(100));
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='SPRING_SESSION_EXPIRY') CREATE INDEX SPRING_SESSION_EXPIRY ON SPRING_SESSION(EXPIRY_TIME);
IF OBJECT_ID('dbo.SPRING_SESSION_ATTRIBUTES','U') IS NULL CREATE TABLE dbo.SPRING_SESSION_ATTRIBUTES(SESSION_PRIMARY_ID char(36) not null references SPRING_SESSION(PRIMARY_ID) on delete cascade,ATTRIBUTE_NAME varchar(200) not null,ATTRIBUTE_BYTES varbinary(max) not null,primary key(SESSION_PRIMARY_ID,ATTRIBUTE_NAME));
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_flow_item') CREATE INDEX relay_flow_item ON flows(route_id,item);

IF OBJECT_ID('dbo.transfer_agents','U') IS NULL CREATE TABLE dbo.transfer_agents(agent_name varchar(40) primary key,folders_data nvarchar(4000) not null,paused bit not null,created_ms bigint not null,code_digest varchar(64),code_until bigint not null default 0,joined_ms bigint,seen_ms bigint,report_data nvarchar(3000));
IF OBJECT_ID('dbo.ai_services','U') IS NULL CREATE TABLE dbo.ai_services(service_id varchar(32) primary key,kind varchar(12) not null,base_url varchar(300) not null,model_name varchar(120) not null,daily_tokens bigint not null,enabled bit not null,created_ms bigint not null,sealed varbinary(max));
IF OBJECT_ID('dbo.ai_agents','U') IS NULL CREATE TABLE dbo.ai_agents(agent_id varchar(40) primary key,purpose nvarchar(2000) not null,services varchar(1000) not null,sources varchar(2000),may_suggest bit not null,check_minutes int not null,next_check bigint not null default 0,notify_call varchar(32),active bit not null,created_ms bigint not null);
IF OBJECT_ID('dbo.ai_messages','U') IS NULL CREATE TABLE dbo.ai_messages(id bigint identity(1,1) primary key,chat_id varchar(36) not null,agent_id varchar(40) not null,service_id varchar(32) not null,actor nvarchar(100) not null,stamp bigint not null,kind varchar(12) not null,body nvarchar(max) not null,tokens bigint not null default 0);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_ai_chat') CREATE INDEX relay_ai_chat ON ai_messages(chat_id,id);
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name='relay_ai_usage') CREATE INDEX relay_ai_usage ON ai_messages(service_id,stamp);
IF OBJECT_ID('dbo.ai_suggestions','U') IS NULL CREATE TABLE dbo.ai_suggestions(id bigint identity(1,1) primary key,chat_id varchar(36) not null,agent_id varchar(40) not null,actor nvarchar(100) not null,stamp bigint not null,action_name varchar(20) not null,target nvarchar(300) not null,detail_data nvarchar(3000),reason nvarchar(500) not null,state varchar(12) not null,decided_by nvarchar(100),decided_ms bigint,outcome nvarchar(300));
