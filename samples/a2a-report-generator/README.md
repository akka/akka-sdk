# A2A report generator

This sample is an A2A (Agent2Agent protocol) agent that generates a report about a topic. The agent answers a topic with a task. A workflow runs the task for about 5 minutes and publishes its progress. The caller follows the updates of the task on a stream, or polls the task with `GetTask`. Two Python clients in `adk-client` call the agent.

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

A report has 100 progress updates with 3 seconds between them. `src/main/resources/application.conf` has both values. To run a shorter report, override them:

```shell
mvn compile exec:java -Dreport.total-updates=10 -Dreport.update-delay=1s
```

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

Reconnect before the task ends:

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

1. `task`: the complete task in its current state. Its status has only the latest progress, for example `Finished part 5 of 100.` The agent does not send the earlier updates again. `artifacts` is empty until the report is ready.
2. `statusUpdate`: one event for each new progress update.
3. `artifactUpdate`: the report.
4. `statusUpdate`: the status `TASK_STATE_COMPLETED`. Then the stream closes.

If the task has already ended, the agent answers with the error `-32004`. Call `GetTask` to read the report.

### Cancel a task

Start a task and keep its stream open. `tee` prints the stream and saves it to a file:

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
        "parts": [{ "text": "wave energy" }]
      }
    }
  }' | tee /tmp/a2a-stream.txt
```

Open a second terminal. Run the commands in [Create tokens](#create-tokens) again to set `A2A_TOKEN`. Then read the task id from the first event of the stream:

```shell
TASK_ID=$(grep -o '"task":{"id":"[^"]*"' /tmp/a2a-stream.txt | cut -d '"' -f 6)
```

Cancel the task:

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

`alice` started the task, so only `alice` can read it. `TASK_ID` comes from the section [Reconnect to a task](#reconnect-to-a-task).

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

`remote_agent.py` runs a `RemoteA2aAgent` in the `Runner` of the Google Agent Development Kit (ADK). It prints the events of the agent. `RemoteA2aAgent` emits an event for the task, for each status update, and for the report. The last event has no text and marks the completed task.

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
