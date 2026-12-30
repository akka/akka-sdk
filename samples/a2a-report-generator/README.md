# A2A report generator

This sample is an A2A (Agent2Agent protocol) agent that generates a report about a topic. The agent answers a topic with a task. A workflow runs the task and publishes its progress. The caller follows the updates of the task on a stream, or polls the task with `GetTask`. Two Python clients in `adk-client` call the agent.

The text of the first message selects the type of the report:

- **Short report**: runs to the end without a question. The text is the topic, for example `solar energy`. A short report has 20 progress updates (`short-updates`) and takes about 1 minute.
- **Long report**: makes some progress, asks the caller for input, and continues with the answer. The text starts with `Long report:`, in upper or lower case, for example `Long report: solar energy`. A long report has 100 progress updates (`long-updates`) and takes about 5 minutes, without the wait for the answer. It asks its question after 10 updates (`question-after`), which is about 30 seconds.

The time between two updates is 3 seconds (`update-delay`). All settings are in the `report` section of `src/main/resources/application.conf`.

To understand the Akka concepts behind this example, see [Development Process](https://doc.akka.io/concepts/development-process.html) in the documentation.

For more information about A2A endpoints, see [Designing A2A Endpoints](https://doc.akka.io/sdk/a2a-endpoints.html).

## Prerequisites

- An [Akka account](https://console.akka.io/register)
- Java 21, for example [Eclipse Adoptium](https://adoptium.net/marketplace/)
- [Apache Maven](https://maven.apache.org/install.html)
- [uv](https://docs.astral.sh/uv/) for the Python clients
- A [Secure Repository Token](https://account.akka.io/token)

## Build

Use Maven to build your project:

```shell
mvn compile
```

## Run locally

To start your service locally, run:

```shell
mvn compile exec:java
```

To run shorter reports, override the settings:

```shell
mvn compile exec:java -Dreport.short-updates=10 -Dreport.long-updates=10 -Dreport.question-after=3 -Dreport.update-delay=1s
```

The times in the next sections are for the default settings.

### Create tokens

All calls need a bearer token, also the call for the Agent Card. The token is a JWT with the issuer `my-issuer` and a `sub` claim. The `sub` claim identifies the caller. A caller can only read, follow, and cancel its own tasks.

A local service does not validate the signature of a token, so you can use unsigned tokens. Create a token for each of the callers `alice` and `bob`:

```shell
base64url() { base64 | tr -d '=\n' | tr '/+' '_-'; }

token() {
  header=$(printf '{"alg":"none"}' | base64url)
  payload=$(printf '{"iss":"my-issuer","sub":"%s"}' "$1" | base64url)
  echo "$header.$payload."
}

export A2A_TOKEN=$(token alice)
export BOB_TOKEN=$(token bob)
```

### Call the agent

The service has the agent at `/a2a/report`. Fetch the Agent Card:

```shell
curl http://localhost:9000/a2a/report/.well-known/agent-card.json \
  -H "Authorization: Bearer $A2A_TOKEN"
```

Start a task and follow it with `SendStreamingMessage`:

```shell
curl -N http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "messageId": "m1",
        "role": "ROLE_USER",
        "parts": [{ "text": "solar energy" }]
      }
    }
  }'
```

The agent sends the task, a status update about every 3 seconds, the report as an artifact, and the status `TASK_STATE_COMPLETED`. Then the stream closes.

### Reconnect to a task

A task continues when the client closes the stream. The client calls `SubscribeToTask` with the task id to follow the task again.

Start a task and close the stream after 10 seconds. `tee` prints the stream and saves it to a file:

```shell
curl -sN --max-time 10 http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "messageId": "m2",
        "role": "ROLE_USER",
        "parts": [{ "text": "wind energy" }]
      }
    }
  }' | tee /tmp/a2a-stream.txt
```

Read the task id from the first event of the stream:

```shell
TASK_ID=$(grep -o '"task":{"id":"[^"]*"' /tmp/a2a-stream.txt | cut -d '"' -f 6)
```

The task ends about 1 minute after its start. Reconnect before it ends:

```shell
curl -N http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 2,
    "method": "SubscribeToTask",
    "params": { "id": "'"$TASK_ID"'" }
  }'
```

The field in `result` shows the kind of each event. The agent sends these events:

1. `task`: the complete task in its current state. Its status has only the latest progress, for example `Finished part 5 of 20.` The agent does not send the earlier updates again. `artifacts` is empty until the report is ready.
2. `statusUpdate`: one event for each new progress update.
3. `artifactUpdate`: the report.
4. `statusUpdate`: the status `TASK_STATE_COMPLETED`. Then the stream closes.

If the task has already ended, the agent answers with the error `-32004`. Call `GetTask` to read the report.

### Answer a question of the agent

A long report asks a question before it continues. The caller sends the answer in a message with the task id.

Start a long report. `tee` prints the stream and saves it to a file:

```shell
curl -sN http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "messageId": "m3",
        "role": "ROLE_USER",
        "parts": [{ "text": "Long report: tidal energy" }]
      }
    }
  }' | tee /tmp/a2a-stream.txt
```

After about 30 seconds, the agent sends a `statusUpdate` with the status `TASK_STATE_INPUT_REQUIRED` and the question. Then the stream closes, and the task waits for the answer.

Read the task id from the first event of the stream:

```shell
TASK_ID=$(grep -o '"task":{"id":"[^"]*"' /tmp/a2a-stream.txt | cut -d '"' -f 6)
```

Send the answer with the task id:

```shell
curl -N http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 2,
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "messageId": "m4",
        "taskId": "'"$TASK_ID"'",
        "role": "ROLE_USER",
        "parts": [{ "text": "the costs" }]
      }
    }
  }'
```

The agent sends the task with the status `TASK_STATE_WORKING`, and the stream follows the report to the status `TASK_STATE_COMPLETED`. The report has the line `Focus: the costs`.

Only the first answer counts. For a second answer, the agent sends the current task and does not change the report. After the task has ended, the agent answers with the error `-32004`.

The task waits 10 minutes for an answer (`input-timeout`). Without an answer, its status changes to `TASK_STATE_FAILED` with the message `No input received.`

### Cancel a task

You need two terminals. Open the second terminal and run the commands in [Create tokens](#create-tokens) again to set `A2A_TOKEN`.

In the first terminal, start a task and keep its stream open. `tee` prints the stream and saves it to a file:

```shell
curl -sN http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "messageId": "m5",
        "role": "ROLE_USER",
        "parts": [{ "text": "wave energy" }]
      }
    }
  }' | tee /tmp/a2a-stream.txt
```

In the second terminal, read the task id from the first event of the stream:

```shell
TASK_ID=$(grep -o '"task":{"id":"[^"]*"' /tmp/a2a-stream.txt | cut -d '"' -f 6)
```

The task ends about 1 minute after its start. Cancel it before it ends:

```shell
curl http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $A2A_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 2,
    "method": "CancelTask",
    "params": { "id": "'"$TASK_ID"'" }
  }'
```

The agent answers with the task. Its status is `TASK_STATE_CANCELED`. The stream in the first terminal gets a `statusUpdate` with the same status and then closes.

Send `CancelTask` again. The agent answers with the error `-32002`, because the task has already ended. Only the owner can cancel a task. Another caller gets the error `-32001`.

### Read a task as another caller

`alice` started the task, so only `alice` can read it. `TASK_ID` is the id of the last task that you read in the sections above.

Read the task with the token of `bob`:

```shell
curl http://localhost:9000/a2a/report \
  -H "Authorization: Bearer $BOB_TOKEN" \
  -H "Content-Type: application/json" \
  -H "A2A-Version: 1.0" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "GetTask",
    "params": { "id": "'"$TASK_ID"'" }
  }'
```

The agent answers with the error `-32001`, as it does for a task that does not exist. Replace `$BOB_TOKEN` with `$A2A_TOKEN` to read the task as `alice`. `SubscribeToTask` and `CancelTask` have the same check.

## Run the Python clients

Run both clients from the `adk-client` folder. Each client takes the topic of the report and the URL of the Agent Card. It reads the bearer token from the environment variable `A2A_TOKEN`. See [Create tokens](#create-tokens).

`protocol_client.py` uses only `a2a-sdk`. It sends the topic and prints the answer. When the answer is a task, it prints each status update and the report as the agent streams them. It polls the task when the agent does not stream, or when the stream ends before the task. When the answer is a message, for example for a blank topic, it also asks for a task that does not exist and prints the error.

```shell
uv run protocol_client.py "solar energy" http://localhost:9000/a2a/report/.well-known/agent-card.json
```

When the task asks for input, `protocol_client.py` prints the question and reads one line from the terminal. It sends the line as the answer and follows the task again. It asks again after a blank line. Press Ctrl+D to stop without an answer. The client then prints the task id and exits with code 1. Start a long report to get the question:

```shell
uv run protocol_client.py "Long report: solar energy" http://localhost:9000/a2a/report/.well-known/agent-card.json
```

`remote_agent.py` runs a `RemoteA2aAgent` in the `Runner` of the Google Agent Development Kit (ADK). It prints the events of the agent. `RemoteA2aAgent` emits an event for the task, for each status update, and for the report. The last event has no text and marks the completed task. `remote_agent.py` does not answer questions, so use it with a short report.

```shell
uv run remote_agent.py "solar energy" http://localhost:9000/a2a/report/.well-known/agent-card.json
```

Both clients exit with code 1 when the call fails.

## Run integration tests

To run the integration tests located in `src/test/java`:

```shell
mvn verify
```

## Deploying

You can use the [Akka Console](https://console.akka.io) to create a project and see the status of your service.

Build container image:

```shell
mvn clean install -DskipTests
```

Install the `akka` CLI as documented in [Install Akka CLI](https://doc.akka.io/operations/cli/installation.html).

Deploy the service using the image tag from above `mvn install`:

```shell
akka service deploy a2a-report-generator a2a-report-generator:tag-name --push
```

Refer to [Deploy and manage services](https://doc.akka.io/operations/services/deploy-service.html)
for more information.

A deployed service validates the signature of each token, so it does not accept the unsigned tokens for local use. Configure a JWT key for the issuer `my-issuer`, as documented in [JSON Web Tokens](https://doc.akka.io/reference/jwts.html). To use tokens of another issuer, change `bearerTokenIssuers` in `ReportA2aEndpoint`.
