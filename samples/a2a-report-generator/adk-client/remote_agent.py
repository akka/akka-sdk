import asyncio
import os
import sys

import httpx
from a2a.client import ClientConfig, ClientFactory
from google.adk.agents.remote_a2a_agent import RemoteA2aAgent
from google.adk.events import Event
from google.adk.runners import Runner
from google.adk.sessions import InMemorySessionService
from google.genai import types

APP_NAME = "report_client"
USER_ID = "user"


def event_text(event: Event) -> str:
    if not event.content or not event.content.parts:
        return ""
    return "".join(part.text or "" for part in event.content.parts)


async def run(topic: str, card_url: str, token: str) -> int:
    http_client = httpx.AsyncClient(
        headers={"Authorization": f"Bearer {token}"}, timeout=600
    )
    agent = RemoteA2aAgent(
        name="report_generator",
        agent_card=card_url,
        a2a_client_factory=ClientFactory(ClientConfig(httpx_client=http_client)),
    )
    session_service = InMemorySessionService()
    session = await session_service.create_session(app_name=APP_NAME, user_id=USER_ID)
    message = types.Content(role="user", parts=[types.Part(text=topic)])
    exit_code = 0

    try:
        async with Runner(
            app_name=APP_NAME, agent=agent, session_service=session_service
        ) as runner:
            async for event in runner.run_async(
                user_id=USER_ID, session_id=session.id, new_message=message
            ):
                print(f"Author: {event.author}")
                print(f"Text: {event_text(event)}")
                print(f"Error message: {event.error_message}")
                print(f"Partial: {event.partial}")
                print()

                if event.error_message:
                    exit_code = 1
    finally:
        await agent.cleanup()
        await http_client.aclose()

    return exit_code


def main() -> int:
    token = os.environ.get("A2A_TOKEN")
    if len(sys.argv) != 3 or not token:
        print(
            "Usage: A2A_TOKEN=<token> uv run remote_agent.py <topic> <card-url>",
            file=sys.stderr,
        )
        return 2

    return asyncio.run(run(sys.argv[1], sys.argv[2], token))


if __name__ == "__main__":
    sys.exit(main())
