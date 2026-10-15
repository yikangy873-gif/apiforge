-- psql reads the password from the container environment without putting it in process arguments.
\getenv app_password AGENT_DB_PASSWORD
CREATE ROLE shared_agent LOGIN PASSWORD :'app_password';
CREATE DATABASE shared_agent OWNER shared_agent;
REVOKE ALL ON DATABASE shared_agent FROM PUBLIC;
GRANT CONNECT ON DATABASE shared_agent TO shared_agent;
