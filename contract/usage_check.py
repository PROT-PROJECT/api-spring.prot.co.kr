"""회원 전용 경로가 센터 앱 사용(center_app_usages)을 PHP 와 같이 남기는지 비교한다. 사용: python3 contract/usage_check.py (compare.py 와 같은 환경). 하루 한 번만 남기는 중복 방지가 Spring 은 메모리에 있어서, Spring 을 새로 띄운 직후에 실행한다"""
import sys,subprocess
import os
P=os.path.join(os.path.dirname(os.path.abspath(__file__)),'compare.py')
sys.argv=['x']; g={'__file__':P}
exec(open(P).read().split("failed = 0")[0], g)
fetch,PHP,SPRING=g['fetch'],g['PHP'],g['SPRING']
def sql(q): return subprocess.run(["docker","exec","api-springprotcokr-mysql-1","mysql","-uroot","-proot","prot","-N","-e",q],capture_output=True,text=True).stdout.strip()
def clear_php_cache():
    import os
    env={**os.environ,"DB_CONNECTION":"mysql","DB_HOST":"127.0.0.1","DB_PORT":"3307","DB_DATABASE":"prot","DB_USERNAME":"root","DB_PASSWORD":"root"}
    subprocess.run(["/opt/homebrew/opt/php@8.5/bin/php","artisan","cache:clear"],cwd=os.environ.get('PHP_API_DIR', os.path.join(os.path.dirname(os.path.abspath(__file__)),'..','..','api.prot.co.kr')),env=env,capture_output=True)
cases=[
 ("IOS 만",{"as":"user","headers":{"X-Client-Platform":"IOS"}}),
 ("ANDROID + 센터2",{"as":"user","headers":{"X-Client-Platform":"ANDROID","X-Center-Id":"2"}}),
 ("플랫폼 없음",{"as":"user","headers":{}}),
 ("잘못된 플랫폼",{"as":"user","headers":{"X-Client-Platform":"WEB"}}),
 ("센터 99",{"as":"user","headers":{"X-Client-Platform":"IOS","X-Center-Id":"99"}}),
 ("센터 abc",{"as":"user","headers":{"X-Client-Platform":"IOS","X-Center-Id":"abc"}}),
 ("트레이너 토큰",{"as":"trainer","headers":{"X-Client-Platform":"IOS"}}),
 ("비로그인",{"headers":{"X-Client-Platform":"IOS"}}),
]
rows={}
for base,name in ((PHP,"PHP"),(SPRING,"Spring")):
    sql("delete from center_app_usages"); clear_php_cache()
    for label,c in cases:
        fetch(base,{"path":"/api/notification-settings",**c})
        fetch(base,{"path":"/api/notification-settings",**c})   # 같은 날 두 번째는 늘지 않는다
    rows[name]=sql("select center_id, center_user_id, platform, used_on = curdate() from center_app_usages order by center_id, platform")
    print(name,"\n"+rows[name])
print("같음" if rows["PHP"]==rows["Spring"] else "다름")
sql("delete from center_app_usages")
