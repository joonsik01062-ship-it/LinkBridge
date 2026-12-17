import sys, os
from PIL import Image, ImageDraw
OUT=sys.argv[1]
S=2048  # 초고해상도로 그린 뒤 줄여 계단 현상 제거
def bez(p0,p1,p2,n=60):
    return [((1-t)**2*p0[0]+2*(1-t)*t*p1[0]+t*t*p2[0], (1-t)**2*p0[1]+2*(1-t)*t*p1[1]+t*t*p2[1]) for t in [i/n for i in range(n+1)]]
SEGS=[[(15,12),(15,35)],[(33,12),(33,35)],[(5,35),(43,35)],bez((15,12),(24,34),(33,12)),[(15,12),(7,33)],[(33,12),(41,33)]]
def bridge(size, color, bg=None, frac=0.62, radius=0.22, width_u=2.8):
    im=Image.new('RGBA',(S,S),(0,0,0,0)); d=ImageDraw.Draw(im)
    if bg: d.rounded_rectangle([0,0,S-1,S-1],radius=int(S*radius),fill=bg)
    k=S*frac/38.0; ox=S/2-24*k; oy=S/2-23.5*k; w=width_u*k
    for seg in SEGS:
        pts=[(ox+x*k,oy+y*k) for x,y in seg]
        d.line(pts,fill=color,width=int(w),joint='curve')
        for x,y in (pts[0],pts[-1]): d.ellipse([x-w/2,y-w/2,x+w/2,y+w/2],fill=color)
    return im.resize((size,size),Image.LANCZOS)
BG=(11,18,32,255); ACC=(79,195,176,255)
master=bridge(1024,ACC,BG)
master.save(f'{OUT}/icon_1024.png')
for name,sz in [('icon.png',512),('128x128.png',128),('128x128@2x.png',256),('64x64.png',64),('32x32.png',32),('StoreLogo.png',50)]+[(f'Square{n}x{n}Logo.png',n) for n in (30,44,71,89,107,142,150,284,310)]:
    # 작은 크기는 선이 굵어야 보인다
    w=2.8 if sz>=100 else 3.6
    bridge(sz,ACC,BG,width_u=w).save(f'{OUT}/{name}')
Image.open(f'{OUT}/icon_1024.png').convert('RGB').save(f'{OUT}/source.png')
bridge(256,ACC,BG).save(f'{OUT}/icon.ico',sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(128,128),(256,256)])
master.save(f'{OUT}/icon.icns')
bridge(44,(0,0,0,255),None,frac=0.86,radius=0,width_u=3.6).save(f'{OUT}/tray-template.png')
os.remove(f'{OUT}/icon_1024.png')
