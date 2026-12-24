# A2A report generator

This sample is an A2A (Agent2Agent protocol) agent that generates a report about a topic. The agent answers a topic with a task. A workflow runs the task for about 10 seconds and publishes its progress. The caller follows the updates of the task on a stream, or polls the task with `GetTask`. Two Python clients in `adk-client` call the agent.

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

### Create tokens

All calls need a bearer token, also the call for the Agent Card. The token is a JWT with the issuer `my-issuer` and a `sub` claim. The `sub` claim identifies the caller. A caller can only read and follow its own tasks.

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

The agent sends the task, a status update about every second, the report as an artifact, and the status `TASK_STATE_COMPLETED`. Then the stream closes.

A client that loses its connection calls `SubscribeToTask` with the task id. The agent sends the current task and the remaining updates.

### Read a task as another caller

`alice` started the task, so only `alice` can read it. Copy the id of the task from the output of the previous command:

```shell
TASK_ID=<task-id>
```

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

The agent answers with the error `-32001`, as it does for a task that does not exist. Replace `$BOB_TOKEN` with `$A2A_TOKEN` to read the task as `alice`. `SubscribeToTask` has the same check.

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
