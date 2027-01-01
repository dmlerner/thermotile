# Create a dedicated HA long-lived token for the tile and write it to the path given (mode 600).
# Needs aiohttp in a venv: python3 -m venv /tmp/v && /tmp/v/bin/pip install aiohttp
# Usage: /tmp/v/bin/python common/tools/mktoken.py ~/.config/<app>/ha_token <app>   (the app name labels the token in HA)
import asyncio, json, sys, aiohttp, os
async def main():
    tok = open(os.path.expanduser('~/homeassistant/ha_token.txt')).read().strip()
    async with aiohttp.ClientSession() as s:
        async with s.ws_connect('http://127.0.0.1:8123/api/websocket') as ws:
            await ws.receive_json()
            await ws.send_json({'type': 'auth', 'access_token': tok})
            r = await ws.receive_json(); assert r['type'] == 'auth_ok', r
            await ws.send_json({'id': 1, 'type': 'auth/long_lived_access_token', 'client_name': (sys.argv[2] if len(sys.argv) > 2 else 'wear app') + ' (Pixel Watch)', 'lifespan': 3650})
            r = await ws.receive_json()
            if not r.get('success'): print(r); sys.exit(1)
            out = sys.argv[1]
            fd = os.open(out, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            os.write(fd, r['result'].encode()); os.close(fd)
            print('ok, written', out)
asyncio.run(main())
