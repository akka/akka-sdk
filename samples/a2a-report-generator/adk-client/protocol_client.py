import asyncio
import sys
import uuid

import httpx
from a2a.client import A2ACardResolver, Client, create_client
from a2a.helpers import get_artifact_text, get_message_text, new_text_message
from a2a.types import GetTaskRequest, Role, SendMessageRequest, Task, TaskState
from a2a.utils.constants import INTERRUPTED_TASK_STATES, TERMINAL_TASK_STATES
from a2a.utils.errors import A2AError, TaskNotFoundError

FINAL_STATES = TERMINAL_TASK_STATES | INTERRUPTED_TASK_STATES

FAILED_STATES = {
    TaskState.TASK_STATE_FAILED,
    TaskState.TASK_STATE_CANCELED,
    TaskState.TASK_STATE_REJECTED,
}


async def get_unknown_task(client: Client) -> int:
    """Return the exit code of a call for a task that does not exist."""
    try:
        task = await client.get_task(GetTaskRequest(id=str(uuid.uuid4())))
    except TaskNotFoundError as error:
        print(f"Unknown task: {error!r}")
        return 0

    print(f"Unknown task: unexpected result {task}")
    return 1


async def poll_task(client: Client, task: Task) -> int:
    """Return the exit code of a task after it reaches a final state."""
    print(f"Task {task.id}: {TaskState.Name(task.status.state)}")

    while task.status.state not in FINAL_STATES:
        await asyncio.sleep(1)
        task = await client.get_task(GetTaskRequest(id=task.id))
        print(f"Task {task.id}: {TaskState.Name(task.status.state)}")

    for artifact in task.artifacts:
        print(f"Artifact {artifact.artifact_id}:")
        print(get_artifact_text(artifact))

    return 1 if task.status.state in FAILED_STATES else 0


async def run(topic: str, card_url: str) -> int:
    async with httpx.AsyncClient() as http_client:
        card = await A2ACardResolver(http_client, card_url).get_agent_card("/")
    print(f"Agent: {card.name}")

    async with await create_client(card) as client:
        request = SendMessageRequest(message=new_text_message(topic, role=Role.ROLE_USER))

        async for response in client.send_message(request):
            if response.HasField("task"):
                return await poll_task(client, response.task)

            print("Message:")
            print(get_message_text(response.message))

        return await get_unknown_task(client)


def main() -> int:
    if len(sys.argv) != 3:
        print("Usage: uv run protocol_client.py <topic> <card-url>", file=sys.stderr)
        return 2

    try:
        return asyncio.run(run(sys.argv[1], sys.argv[2]))
    except A2AError as error:
        print(f"Call failed: {error!r}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
