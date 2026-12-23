import asyncio
import sys

import httpx
from a2a.client import A2ACardResolver, create_client
from a2a.helpers import get_message_text, new_text_message
from a2a.types import Role, SendMessageRequest
from a2a.utils.errors import A2AError


async def run(topic: str, card_url: str) -> int:
    async with httpx.AsyncClient() as http_client:
        card = await A2ACardResolver(http_client, card_url).get_agent_card("/")
    print(f"Agent: {card.name}")

    async with await create_client(card) as client:
        request = SendMessageRequest(message=new_text_message(topic, role=Role.ROLE_USER))

        async for response in client.send_message(request):
            if not response.HasField("message"):
                print(f"The answer is not a message: {response}", file=sys.stderr)
                return 1

            print("Message:")
            print(get_message_text(response.message))

    return 0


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
