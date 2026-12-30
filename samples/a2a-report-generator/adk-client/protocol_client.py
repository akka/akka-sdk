import asyncio
import os
import sys
import uuid

import httpx
from a2a.client import A2ACardResolver, Client, ClientConfig, create_client
from a2a.helpers import get_artifact_text, get_message_text, new_text_message
from a2a.types import (
    Artifact,
    GetTaskRequest,
    Role,
    SendMessageRequest,
    Task,
    TaskState,
    TaskStatus,
)
from a2a.utils.constants import INTERRUPTED_TASK_STATES, TERMINAL_TASK_STATES
from a2a.utils.errors import A2AError, TaskNotFoundError

FINAL_STATES = TERMINAL_TASK_STATES | INTERRUPTED_TASK_STATES

FAILED_STATES = {
    TaskState.TASK_STATE_FAILED,
    TaskState.TASK_STATE_CANCELED,
    TaskState.TASK_STATE_REJECTED,
}


def print_status(task_id: str, status: TaskStatus) -> None:
    line = f"Task {task_id}: {TaskState.Name(status.state)}"
    text = get_message_text(status.message)
    print(f"{line}: {text}" if text else line)


def print_artifact(artifact: Artifact) -> None:
    print(f"Artifact {artifact.artifact_id}:")
    print(get_artifact_text(artifact))


def print_task(task: Task) -> None:
    print_status(task.id, task.status)

    for artifact in task.artifacts:
        print_artifact(artifact)


async def get_unknown_task(client: Client) -> int:
    """Return the exit code of a call for a task that does not exist."""
    try:
        task = await client.get_task(GetTaskRequest(id=str(uuid.uuid4())))
    except TaskNotFoundError as error:
        print(f"Unknown task: {error!r}")
        return 0

    print(f"Unknown task: unexpected result {task}")
    return 1


async def poll_task(client: Client, task_id: str) -> TaskState:
    """Return the final state of a task."""
    while True:
        await asyncio.sleep(1)
        task = await client.get_task(GetTaskRequest(id=task_id))
        print_task(task)

        if task.status.state in FINAL_STATES:
            return task.status.state


def read_answer() -> str:
    """Return the first line from the terminal that is not blank."""
    while True:
        answer = input("Your answer: ")
        if answer.strip():
            return answer


async def send_text(
    client: Client, text: str, task_id: str | None = None
) -> tuple[str | None, TaskState | None]:
    """Return the id and the last state of the task. Both are None without a task."""
    message = new_text_message(text, task_id=task_id, role=Role.ROLE_USER)
    state = None

    try:
        async for response in client.send_message(SendMessageRequest(message=message)):
            if response.HasField("task"):
                task_id = response.task.id
                state = response.task.status.state
                print_task(response.task)
            elif response.HasField("status_update"):
                state = response.status_update.status.state
                print_status(task_id, response.status_update.status)
            elif response.HasField("artifact_update"):
                print_artifact(response.artifact_update.artifact)
            else:
                print("Message:")
                print(get_message_text(response.message))
    except A2AError as error:
        if task_id is None:
            raise
        print(f"Stream failed: {error!r}", file=sys.stderr)

    if task_id is not None and state not in FINAL_STATES:
        state = await poll_task(client, task_id)

    return task_id, state


async def send_topic(client: Client, topic: str) -> int:
    """Return the exit code of a call with the topic of a report."""
    task_id, state = await send_text(client, topic)

    if task_id is None:
        return await get_unknown_task(client)

    while state == TaskState.TASK_STATE_INPUT_REQUIRED:
        try:
            answer = read_answer()
        except EOFError:
            print(f"\nNo answer for task {task_id}", file=sys.stderr)
            return 1

        _, state = await send_text(client, answer, task_id)

    return 1 if state in FAILED_STATES else 0


async def run(topic: str, card_url: str, token: str) -> int:
    headers = {"Authorization": f"Bearer {token}"}

    async with httpx.AsyncClient(headers=headers) as http_client:
        card = await A2ACardResolver(http_client, card_url).get_agent_card("/")
        print(f"Agent: {card.name}")

        config = ClientConfig(httpx_client=http_client)
        async with await create_client(card, config) as client:
            return await send_topic(client, topic)


def main() -> int:
    token = os.environ.get("A2A_TOKEN")
    if len(sys.argv) != 3 or not token:
        print(
            "Usage: A2A_TOKEN=<token> uv run protocol_client.py <topic> <card-url>",
            file=sys.stderr,
        )
        return 2

    try:
        return asyncio.run(run(sys.argv[1], sys.argv[2], token))
    except A2AError as error:
        print(f"Call failed: {error!r}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
