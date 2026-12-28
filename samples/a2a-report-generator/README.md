# A2A report generator

This sample is an A2A (Agent2Agent protocol) agent that generates a report about a topic. The agent answers a topic with a task. A workflow runs the task, and the caller polls the task with `GetTask`. Two Python clients in `adk-client` call the agent.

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

The service has the agent at `/a2a/report`. Fetch the Agent Card:

```shell
curl http://localhost:9000/a2a/report/.well-known/agent-card.json
```

## Run the Python clients

Run both clients from the `adk-client` folder. Each client takes the topic of the report and the URL of the Agent Card.

`protocol_client.py` uses only `a2a-sdk`. It sends the topic and prints the answer. When the answer is a task, it polls the task until it ends and prints the artifacts. When the answer is a message, for example for a blank topic, it also asks for a task that does not exist and prints the error.

```shell
uv run protocol_client.py "solar energy" http://localhost:9000/a2a/report/.well-known/agent-card.json
```

`remote_agent.py` runs a `RemoteA2aAgent` in the `Runner` of the Google Agent Development Kit (ADK). It prints the events of the agent. `RemoteA2aAgent` does not poll tasks. It emits an event with an error message when the answer is a working task, and the client exits with code 1.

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
