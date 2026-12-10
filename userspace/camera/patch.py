import os,re,sys
D=sys.argv[1]; n={'build':0,'burst':0,'rep':0,'att':0,'add':0,'rem':0}
B='Landroid/hardware/camera2/CaptureRequest$Builder;->build()Landroid/hardware/camera2/CaptureRequest;'
RB='Landroid/hardware/camera2/CameraCaptureSession;->setRepeatingBurst(Ljava/util/List;Landroid/hardware/camera2/CameraCaptureSession$CaptureCallback;Landroid/os/Handler;)I'
RR='Landroid/hardware/camera2/CameraCaptureSession;->setRepeatingRequest(Landroid/hardware/camera2/CaptureRequest;Landroid/hardware/camera2/CameraCaptureSession$CaptureCallback;Landroid/os/Handler;)I'
for root,_,fs in os.walk(D):
    if '/q5q/' in root: continue
    for f in fs:
        if not f.endswith('.smali'): continue
        p=os.path.join(root,f); s=open(p,encoding='utf-8').read(); o=s
        def rep(s,old,new,key):
            pat=re.compile(r'invoke-virtual(/range)? (\{[^}]*\}), '+re.escape(old))
            c=len(pat.findall(s)); n[key]+=c
            return pat.sub(lambda m:'invoke-static'+(m.group(1) or '')+' '+m.group(2)+', '+new, s)
        s=rep(s,B,'Lq5q/cam/Q;->build(Landroid/hardware/camera2/CaptureRequest$Builder;)Landroid/hardware/camera2/CaptureRequest;','build')
        s=rep(s,RB,'Lq5q/cam/Q;->setRepeatingBurst(Landroid/hardware/camera2/CameraCaptureSession;Ljava/util/List;Landroid/hardware/camera2/CameraCaptureSession$CaptureCallback;Landroid/os/Handler;)I','burst')
        s=rep(s,RR,'Lq5q/cam/Q;->setRepeatingRequest(Landroid/hardware/camera2/CameraCaptureSession;Landroid/hardware/camera2/CaptureRequest;Landroid/hardware/camera2/CameraCaptureSession$CaptureCallback;Landroid/os/Handler;)I','rep')
        s=rep(s,'Landroid/hardware/camera2/CaptureRequest$Builder;->addTarget(Landroid/view/Surface;)V','Lq5q/cam/Q;->addTarget(Landroid/hardware/camera2/CaptureRequest$Builder;Landroid/view/Surface;)V','add')
        s=rep(s,'Landroid/hardware/camera2/CaptureRequest$Builder;->removeTarget(Landroid/view/Surface;)V','Lq5q/cam/Q;->removeTarget(Landroid/hardware/camera2/CaptureRequest$Builder;Landroid/view/Surface;)V','rem')
        if p.endswith('com/sec/android/app/camera/Camera.smali'):
            m=re.search(r'(\.method public final onResume\(\)V\n\s*\.locals \d+\n)',s)
            if m:
                s=s[:m.end()]+'\n    invoke-static {p0}, Lq5q/cam/Q;->attach(Landroid/app/Activity;)V\n'+s[m.end():]; n['att']+=1
        if s!=o: open(p,'w',encoding='utf-8').write(s)
print(n)

# M499: tasto anteprima -> Galleria Q5Q diretta
SC='Landroid/content/Intent;->setClassName(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;'
g=0
for rel in ('smali_classes3/n7/b.smali','smali_classes4/ui/u.smali'):
    p=os.path.join(D,rel); s=open(p,encoding='utf-8').read()
    pat=re.compile(r'invoke-virtual(/range)? (\{[^}]*\}), '+re.escape(SC))
    g+=len(pat.findall(s))
    s=pat.sub(lambda m:'invoke-static'+(m.group(1) or '')+' '+m.group(2)+', Lq5q/cam/Q;->galleria(Landroid/content/Intent;Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;', s)
    open(p,'w',encoding='utf-8').write(s)
print('galleria', g)
