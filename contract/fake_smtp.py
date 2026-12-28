#!/usr/bin/env python3
"""가짜 SMTP 서버: 받은 메일을 JSON 한 줄씩 파일에 적는다 (관리자 비밀번호 찾기 인증번호를 PHP 와 Spring 이 같은 방식으로 보내는지 시험용).
사용: python3 contract/fake_smtp.py [포트=2525] [출력파일=/tmp/fake-smtp.jsonl]
   PHP: MAIL_MAILER=smtp MAIL_HOST=127.0.0.1 MAIL_PORT=2525 MAIL_ENCRYPTION=   /   Spring: MAIL_HOST=127.0.0.1 MAIL_PORT=2525 MAIL_ENCRYPTION=
 줄 모양: {"from","to":[...],"subject","content_type","body"}  (제목과 본문은 해독한 글자)"""
import asyncio, email, email.policy, json, sys

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 2525
OUT = sys.argv[2] if len(sys.argv) > 2 else "/tmp/fake-smtp.jsonl"


async def session(reader, writer):
    send = lambda s: (writer.write((s + "\r\n").encode()), None)[1]
    send("220 fake-smtp ready")
    sender, rcpts = "", []
    while True:
        line = (await reader.readline()).decode(errors="replace").rstrip("\r\n")
        if not line:
            break
        cmd = line.upper()
        if cmd.startswith(("EHLO", "HELO")):
            send("250 fake-smtp")
        elif cmd.startswith("MAIL FROM"):
            sender, rcpts = line[10:].strip(" <>"), []
            send("250 ok")
        elif cmd.startswith("RCPT TO"):
            rcpts.append(line[8:].strip(" <>"))
            send("250 ok")
        elif cmd == "DATA":
            send("354 end with .")
            raw = b""
            while True:
                l = await reader.readline()
                if l in (b".\r\n", b""):
                    break
                raw += l[1:] if l.startswith(b"..") else l
            msg = email.message_from_bytes(raw, policy=email.policy.default)
            part = msg.get_body(preferencelist=("html", "plain")) or msg
            with open(OUT, "a") as f:
                f.write(json.dumps({"from": sender, "to": rcpts, "subject": str(msg["Subject"]), "content_type": part.get_content_type(), "body": part.get_content().strip()}, ensure_ascii=False) + "\n")
            send("250 queued")
        elif cmd == "QUIT":
            send("221 bye")
            break
        elif cmd == "RSET":
            send("250 ok")
        else:
            send("250 ok")
        await writer.drain()
    await writer.drain()
    writer.close()


async def main():
    server = await asyncio.start_server(session, "127.0.0.1", PORT)
    async with server:
        await server.serve_forever()


asyncio.run(main())
