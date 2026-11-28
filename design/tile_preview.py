from PIL import Image, ImageDraw, ImageChops
S=16; U=24*S
def canvas(bg=(23,37,58,255)):
    im=Image.new("RGBA",(U,U),(0,0,0,0))
    d=ImageDraw.Draw(im)
    if bg: d.rounded_rectangle([0,0,U-1,U-1],radius=int(U*0.22),fill=bg)
    return im,d

def sil(d, shapes, color=(255,255,255,255)):
    m=Image.new("L",(U,U),0); md=ImageDraw.Draw(m)
    for s in shapes:
        if s[0]=="rr": md.rounded_rectangle([s[1]*S,s[2]*S,s[3]*S,s[4]*S],radius=s[5]*S,fill=255)
        elif s[0]=="el": md.ellipse([s[1]*S,s[2]*S,s[3]*S,s[4]*S],fill=255)
        elif s[0]=="pl": md.polygon([(x*S,y*S) for x,y in s[1]],fill=255)
        elif s[0]=="ln": md.line([(s[1]*S,s[2]*S),(s[3]*S,s[4]*S)],fill=255,width=int(s[5]*S))
        elif s[0]=="arc": md.arc([s[1]*S,s[2]*S,s[3]*S,s[4]*S],s[5],s[6],fill=255,width=int(s[7]*S))
        elif s[0]=="dot": md.ellipse([(s[1]-s[3])*S,(s[2]-s[3])*S,(s[1]+s[3])*S,(s[2]+s[3])*S],fill=255)
    return m

def outline(d, outer, inner):
    mo=sil(d,outer); mi=sil(d,inner)
    mo=Image.composite(Image.new("L",(U,U),0),mo,mi)
    return mo

# A: 拱门 + 钥孔（Heimdall 的门）
def iconA():
    im,d=canvas()
    outer=[("rr",5.5,9.5,18.5,20.5,0),("el",5.5,3.5,18.5,15.5)]
    inner=[("rr",8.5,12.5,15.5,20.5,0),("el",8.5,6.5,15.5,12.5)]
    m=outline(d,outer,inner)
    dm=Image.new("L",(U,U),0); dd=ImageDraw.Draw(dm)
    dd.ellipse([10.7*S,8.2*S,13.3*S,10.8*S],fill=255)
    dd.polygon([(11.2*S,10.2*S),(12.8*S,10.2*S),(13.1*S,14.4*S),(10.9*S,14.4*S)],fill=255)
    m=ImageChops.lighter(m,dm)
    im.paste((255,255,255,255),(0,0),m)
    return im

# B: 桥面 + 三节点（MCP 连接）
def iconB():
    im,d=canvas()
    m=sil(d,[
        ("ln",4.0,9.0,20.0,9.0,2.0),          # 桥面
        ("arc",5.0,6.0,19.0,20.0,0,180,2.0),  # 桥拱
        ("ln",7.0,13.6,7.0,20.0,2.0),
        ("ln",17.0,13.6,17.0,20.0,2.0),
    ])
    dm=Image.new("L",(U,U),0); dd=ImageDraw.Draw(dm)
    for x in (6.5,12.0,17.5):
        dd.ellipse([(x-1.4)*S,2.2*S,(x+1.4)*S,5.0*S],fill=255)
    m=ImageChops.lighter(m,dm)
    # 挖掉节点与桥面重叠的白块，让节点像悬浮
    im.paste((255,255,255,255),(0,0),m)
    return im

# C: 盾形 + 桥拱（守 + 桥）
def iconC():
    im,d=canvas()
    shield=[("pl",[(12,2.6),(20.2,5.6),(20.2,12.2),(12,21.4),(3.8,12.2),(3.8,5.6)])]
    mo=sil(d,shield)
    inner=[("pl",[(12,5.4),(17.6,7.5),(17.6,11.7),(12,18.2),(6.4,11.7),(6.4,7.5)])]
    mi=sil(d,inner)
    m=Image.composite(Image.new("L",(U,U),0),mo,mi)
    dm=Image.new("L",(U,U),0); dd=ImageDraw.Draw(dm)
    dd.arc([7.4*S,10.6*S,16.6*S,19.8*S],180,360,fill=255,width=int(2.0*S))
    dd.rectangle([7.4*S,14.6*S,16.6*S,16.2*S],fill=255)
    m=ImageChops.lighter(m,dm)
    im.paste((255,255,255,255),(0,0),m)
    return im

icons=[("A 拱门钥孔",iconA()),("B 桥面节点",iconB()),("C 盾形桥拱",iconC())]
P=192; pad=24; W=len(icons)*P+ (len(icons)+1)*pad; H=P*2+pad*3
out=Image.new("RGBA",(W,H),(246,243,236,255))
for i,(name,ic) in enumerate(icons):
    small=ic.resize((P,P),Image.LANCZOS)
    x=pad+i*(P+pad)
    out.alpha_composite(small,(x,pad))                       # 深底
    light=Image.new("RGBA",(P,P),(255,255,255,0))
    dark=Image.new("RGBA",(P,P),(0,0,0,255))
    for y in range(P):
        for _ in range(0):
            pass
    # 浅底版本：把白色像素染成深色
    ld=Image.new("RGBA",(P,P),(255,255,255,255))
    tint=small.copy(); px=tint.load(); ldpx=ld.load()
    for yy in range(P):
        for xx in range(P):
            r,g,b,a=px[xx,yy]
            if a>10 and r>200: px[xx,yy]=(26,32,44,a)
    ld.alpha_composite(tint)
    out.alpha_composite(ld,(x,pad*2+P))
    d2=ImageDraw.Draw(out)
    d2.text((x+4,4),name,fill=(40,40,50,255))
out=out.convert("RGB")
out.save("/sdcard/Download/DSH-Go/tile-icons-preview.png")
print("saved",out.size)
