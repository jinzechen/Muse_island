#!/usr/bin/env python3
"""画启动图标:和 DefaultArtwork 同一座中性小岛(深色底、浅色胶囊、声波条、黄色轨道点)。
仓库里没有角色素材,图标也是现画的。改了默认图案就重跑这个脚本。"""
from PIL import Image, ImageDraw
import math, pathlib
S=1024; img=Image.new("RGB",(S,S),(16,16,20)); d=ImageDraw.Draw(img,"RGBA")
# radial-ish background
for r in range(720,0,-4):
    t=r/720; c=tuple(int(a+(b-a)*t) for a,b in zip((38,38,46),(16,16,20)))
    d.ellipse([S/2-r,S/2-140-r,S/2+r,S/2-140+r],fill=c)
cx=cy=S/2; R=S*0.40
d.ellipse([cx-R*0.92,cy-R*0.92,cx+R*0.92,cy+R*0.92],outline=(255,255,255,46),width=6)
a=-math.pi/2+0.6; dx,dy=cx+R*0.92*math.cos(a),cy+R*0.92*math.sin(a)
d.ellipse([dx-30,dy-30,dx+30,dy+30],fill=(255,214,10))
pw,ph,py=R*1.30,R*0.53,cy-R*0.07
d.rounded_rectangle([cx-pw/2,py-ph/2,cx+pw/2,py+ph/2],radius=ph/2,fill=(242,242,247))
for i,amp in ((-1,.62),(0,1.0),(1,.74)):
    bh=ph*0.58*amp; x=cx+i*R*0.28
    d.line([x,py-bh/2,x,py+bh/2],fill=(23,23,28),width=int(R*0.10))
    for y in (py-bh/2,py+bh/2): d.ellipse([x-R*0.05,y-R*0.05,x+R*0.05,y+R*0.05],fill=(23,23,28))
for i,w in enumerate((R*0.62,R*0.42)):
    y=cy+R*(0.46+i*0.18); d.line([cx-w/2,y,cx+w/2,y],fill=(255,255,255,110-i*35),width=13)
    for x in (cx-w/2,cx+w/2): d.ellipse([x-6,y-6,x+6,y+6],fill=(255,255,255,110-i*35))
out=pathlib.Path(__file__).parent/"app/res/drawable-xxxhdpi"; out.mkdir(parents=True,exist_ok=True)
img.resize((512,512),Image.LANCZOS).save(out/"ic_launcher.png")
print(out/"ic_launcher.png")
