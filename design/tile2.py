from PIL import Image, ImageDraw, ImageChops, ImageFont
S=16; U=24*S
def mask(shapes):
    m=Image.new("L",(U,U),0); d=ImageDraw.Draw(m)
    for s in shapes:
        t=s[0]
        if t=="rr": d.rounded_rectangle([v*S for v in s[1:5]],radius=s[5]*S,fill=255)
        elif t=="el": d.ellipse([v*S for v in s[1:5]],fill=255)
        elif t=="pl": d.polygon([(x*S,y*S) for x,y in s[1]],fill=255)
        elif t=="ln": d.line([(s[1]*S,s[2]*S),(s[3]*S,s[4]*S)],fill=255,width=int(s[5]*S))
        elif t=="arc": d.arc([v*S for v in s[1:5]],s[5],s[6],fill=255,width=int(s[7]*S))
    return m
def unite(*ms):
    r=ms[0]
    for m in ms[1:]: r=ImageChops.lighter(r,m)
    return r
def ring(outer,inner): return ImageChops.subtract(mask(outer),mask(inner))

def A():  # 拱门钥孔
    o=[("rr",5.0,9.0,19.0,21.0,0),("el",5.0,2.4,19.0,15.6)]
    i=[("rr",8.2,12.2,15.8,21.0,0),("el",8.2,5.6,15.8,12.8)]
    key=unite(mask([("el",10.6,7.6,13.4,10.4)]),
              mask([("pl",[(11.0,9.6),(13.0,9.6),(13.3,15.0),(10.7,15.0)])]))
    return unite(ring(o,i),key)

def B():  # 桥：横梁 + 双墩 + 拱 + 三节点
    deck=mask([("rr",3.4,7.0,20.6,9.4,1.0)])
    piers=unite(mask([("ln",6.2,9.4,6.2,20.6,2.4)]),mask([("ln",17.8,9.4,17.8,20.6,2.4)]))
    arch=mask([("arc",5.4,7.0,18.6,22.0,0,180,2.0)])
    nodes=unite(*[mask([("el",x-1.35,1.9,x+1.35,4.6)]) for x in (6.2,12.0,17.8)])
    return unite(deck,piers,arch,nodes)

def C():  # 盾形 + 桥拱
    sh=[("pl",[(12,2.4),(20.4,5.6),(20.4,12.0),(12,21.6),(3.6,12.0),(3.6,5.6)])]
    hole=[("pl",[(12,5.2),(17.8,7.4),(17.8,11.4),(12,18.4),(6.2,11.4),(6.2,7.4)])]
    arch=unite(mask([("arc",7.2,9.2,16.8,18.8,180,360,1.8)]),
               mask([("rr",7.2,10.6,16.8,12.4,0)]))
    return unite(ring(sh,hole),mask([("rr",7.2,15.0,16.8,16.8,0)]))

cands=[("A  arch+keyhole",A()),("B  bridge+nodes",B()),("C  shield+bridge",C())]
P=200; pad=22
W=len(cands)*(P+pad)+pad; H=P*2+pad*3+26
out=Image.new("RGB",(W,H),(246,243,236))
d=ImageDraw.Draw(out)
for i,(name,mk) in enumerate(cands):
    x=pad+i*(P+pad)
    small=mk.resize((P,P),Image.LANCZOS)
    dark=Image.new("RGBA",(P,P),(23,37,58,255))
    white=Image.new("RGBA",(P,P),(255,255,255,255))
    dark.paste(white,(0,0),small)
    out.paste(dark.convert("RGB"),(x,pad))
    light=Image.new("RGBA",(P,P),(246,243,236,255))
    ink=Image.new("RGBA",(P,P),(26,32,44,255))
    light.paste(ink,(0,0),small)
    out.paste(light.convert("RGB"),(x,pad*2+P))
    d.text((x+2,4),name,fill=(40,40,50))
out.save("/sdcard/Download/DSH-Go/tile-icons-preview.png")
print("ok",out.size)
