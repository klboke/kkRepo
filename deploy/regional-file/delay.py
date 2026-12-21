"""Inject latency only on the regional JVM's PostgreSQL connection in the lab."""
import asyncio
from pathlib import Path


async def pipe(reader, writer):
    while chunk := await reader.read(65536):
        writer.write(chunk)
        await writer.drain()
    writer.write_eof()


async def respond(reader, writer):
    loop = asyncio.get_running_loop()
    while chunk := await reader.read(65536):
        pending = Path("/tmp/slow").exists()
        if pending:
            # Pipeline chunks from the same reply, delaying each by the same amount.
            loop.call_later(0.040, writer.write, chunk)
        else:
            writer.write(chunk)
        await writer.drain()
    await asyncio.sleep(0.041)
    writer.write_eof()


async def proxy(client, client_writer):
    reader, writer = await asyncio.open_connection("pg", 5432)
    try:
        await asyncio.gather(pipe(client, writer), respond(reader, client_writer))
    finally:
        client_writer.close()
        writer.close()


async def serve():
    async with await asyncio.start_server(proxy, "0.0.0.0", 5432) as server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(serve())
