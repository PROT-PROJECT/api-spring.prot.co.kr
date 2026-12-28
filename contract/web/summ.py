import json,sys
d=json.load(open(sys.argv[1]))
for k,v in d.items():
    errs=[a for a in v['api'] if a['s']>=400]
    flag=[]
    if errs: flag.append(' '.join(f"{a['m']} {a['u']} {a['s']}({a['be']})" for a in errs)[:230])
    if v['pageerrors']: flag.append('PE:'+v['pageerrors'][0][:90])
    if v['textLen']<30: flag.append('빈화면 len=%d'%v['textLen'])
    if v['final']!=v['path'] and k.split('|')[1]!='login': flag.append('→'+v['final'][:50])
    if v['dialogs']: flag.append('알림:'+v['dialogs'][0][:40])
    if flag: print(k,'|',' ; '.join(flag))
print(len(d))
