Relay agent

1. Install Java 21 on this machine.
2. Put the agent.properties file you downloaded from Relay in this folder.
3. Open agent.properties and check the allow lines. The agent only touches folders inside them, whatever is set in Relay.
4. Start the agent:
   Mac or Linux: sh start-agent.sh
   Windows: start-agent.bat

The install code works once and for 24 hours. The agent then makes its own key in the state folder and no longer needs the code.
On Linux, relay-agent.service shows how to keep the agent running.
Do not copy the state folder to another machine. Create a second agent in Relay instead.
