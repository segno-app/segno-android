"""Writes the launcher, themed and notification icons (res/drawable) from SegnoAppIcon.svg and SegnoAppIcon-16.svg (spec §15)."""
import re
import os
SRC=os.path.dirname(os.path.abspath(__file__))+'/'
OUT=os.path.join(SRC,'..','..','app','src','main','res','drawable')+'/'
s=open(SRC+'SegnoAppIcon.svg').read()
bars=re.search(r'<g id="bars">(.*?)\n  </g>',s,re.S).group(1)
teal_d=re.findall(r' d="([^"]+)"', re.search(r'<g fill="url\(#amber\)">(.*?)</g>',bars,re.S).group(1))

def tx(d, k, dx=0.0, dy=0.0):
    toks=re.findall(r'[MLCZ]|-?[\d.]+', d); out=[]; nums=[]
    def flush():
        for i in range(0,len(nums),2):
            out.append('%.3f,%.3f' % (54+(nums[i]-512)*k+dx, 54+(nums[i+1]-512)*k+dy))
        nums.clear()
    for t in toks:
        if t in 'MLCZ':
            flush(); out.append(t)
        else: nums.append(float(t))
    flush()
    r=''; prev=None
    for t in out:
        if t in 'MLCZ': r+=t; prev='cmd'
        else:
            r+=(' ' if prev=='num' else '')+t; prev='num'
    return r

K=72/824
data=''.join(tx(d,K) for d in teal_d)
shadow=''.join(tx(d,K,0,0.528) for d in teal_d)
def m(v): return 54+(v-512)*K
fg=f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Segno adaptive icon: foreground layer, the S of level-meter bars inside the 66 dp safe zone. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#FF000000" android:fillAlpha="0.35"
        android:pathData="{shadow}"/>
    <path android:pathData="{data}">
        <aapt:attr name="android:fillColor">
            <gradient android:type="radial" android:centerX="{m(527.18):.3f}" android:centerY="{m(509.18):.3f}" android:gradientRadius="{296.24*K:.3f}">
                <item android:offset="0.4" android:color="#FFE4FAFB"/>
                <item android:offset="0.62" android:color="#FFC9F0F2"/>
                <item android:offset="0.7" android:color="#FF68C3CA"/>
                <item android:offset="0.8" android:color="#FF47A8B1"/>
                <item android:offset="1.0" android:color="#FF2B7A82"/>
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="{data}">
        <aapt:attr name="android:fillColor">
            <gradient android:type="linear" android:startX="54" android:startY="{m(206.22):.3f}" android:endX="54" android:endY="{m(812.15):.3f}">
                <item android:offset="0" android:color="#38FFFFFF"/>
                <item android:offset="0.45" android:color="#00FFFFFF"/>
                <item android:offset="0.6" android:color="#00000000"/>
                <item android:offset="1" android:color="#2900282C"/>
            </gradient>
        </aapt:attr>
    </path>
</vector>
'''
bg='''<?xml version="1.0" encoding="utf-8"?>
<!-- Segno adaptive icon: background layer, the dark tile with its cool top lift. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient android:type="linear" android:startX="0" android:startY="0" android:endX="0" android:endY="108">
                <item android:offset="0" android:color="#FF2A2F31"/>
                <item android:offset="0.45" android:color="#FF17191A"/>
                <item android:offset="1" android:color="#FF101112"/>
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient android:type="radial" android:centerX="54" android:centerY="20" android:gradientRadius="72">
                <item android:offset="0" android:color="#1AD3F1F3"/>
                <item android:offset="1" android:color="#00D3F1F3"/>
            </gradient>
        </aapt:attr>
    </path>
</vector>
'''
mono=f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Segno themed icon: monochrome layer, the S bars alone. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#FFFFFFFF"
        android:pathData="{''.join(tx(d,K*0.955) for d in teal_d)}"/>
</vector>
'''
# Status bar icon: the solid cells of the 16 px master (cells of 64 on 1024), glyph 256..768 mapped to 2..22.
s16=open(SRC+'SegnoAppIcon-16.svg').read()
b16=re.search(r'<g id="bars">.*?<g fill="url\(#amber\)">(.*?)</g>',s16,re.S).group(1)
cells=[]
for p in re.finditer(r'<path d="M(\d+) (\d+) L(\d+) \d+ L\d+ (\d+) L\d+ \d+ Z"(/?>| fill-opacity)',b16):
    if p.group(5)!='/>': continue
    x0,y0,x1,y1=map(int,p.group(1,2,3,4)); c=lambda v:2+(v-256)*20/512
    cells.append('M%g,%gH%gV%gH%gZ'%(c(x0),c(y0),c(x1),c(y1),c(x0)))
stat=f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Segno notification small icon: the S of the 16 px icon master, solid cells only. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FFFFFFFF" android:pathData="{''.join(cells)}"/>
</vector>
'''
for name,body in [('ic_launcher_foreground.xml',fg),('ic_launcher_background.xml',bg),('ic_launcher_monochrome.xml',mono),('ic_stat_segno.xml',stat)]:
    open(OUT+name,'w').write(body)

