import re,sys
for n,l in enumerate(open(sys.argv[1],encoding='utf-8'),1):
    s=None;i=0;q=None
    while i<len(l):
        c=l[i]
        if q:
            if c=='\\': i+=2; continue
            if c==q: q=None
        elif c in '"\'': q=c
        elif l.startswith('//',i): s=i;break
        i+=1
    if s is None: continue
    cm=l[s+2:].strip()
    if re.search(r'[A-Za-z_\])]\s*(\(.*\)|=\s*[^=].*)\s*;\s*\}?\s*$',cm) and re.search(r'[;{]\s*$|\);',cm):
        print(n, cm[:200])
