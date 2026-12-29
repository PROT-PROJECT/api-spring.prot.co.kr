#!/usr/bin/env python3
"""커밋된 prot-routes.conf 가 지금 핸들러, php-routes.txt, php-only.txt 로 gen.py 를 돌린 결과와 같은지 검사한다 (다르면 종료 코드 1).
핸들러를 더하거나 지웠는데 지도를 다시 만들지 않으면 그 라우트가 PHP 로 남거나 없는 핸들러로 가므로, CI 가 막는다.
고치는 법: python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf
전환용 스위치(prot-switch-cutover.conf)도 같이 본다 (groups.py): 모든 라우트가 그룹 줄 하나에만 걸리는지, prot-switch.conf 와 끝 map 이 같은지."""
import contextlib, difflib, io, pathlib, sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import gen, groups

buf = io.StringIO()
with contextlib.redirect_stdout(buf):
    gen.main()
committed = (gen.ROOT / "deploy/nginx/prot-routes.conf").read_text()
bad = groups.problems()
for l in bad[:10]:
    print("전환 스위치:", l)
if buf.getvalue() == committed:
    print("지도가 최신입니다")
    sys.exit(1 if bad else 0)
diff = [l for l in difflib.unified_diff(committed.splitlines(), buf.getvalue().splitlines(), "커밋된 지도", "gen.py 결과", lineterm="", n=0) if l[:1] in "+-" and l[:3] not in ("+++", "---")]
print("prot-routes.conf 가 gen.py 결과와 다릅니다 (줄 %d개). 다시 만들어 커밋하세요: python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf" % len(diff))
for l in diff[:6]:
    print(" ", l[:140])
sys.exit(1)
