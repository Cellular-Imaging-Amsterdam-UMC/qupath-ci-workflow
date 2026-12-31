// Run via QuPath script with the installed extensions, QUPATH_BASE and an isolated diagnostics profile.
import java.awt.Color
import java.awt.image.BufferedImage
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javafx.application.Platform
import javafx.stage.Stage
import javafx.stage.Window
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.images.ImageData

def userDirectory = (System.getenv('CI_WORKFLOW_USER_PATH') ? new File(System.getenv('CI_WORKFLOW_USER_PATH')) :
        new File(System.getenv('QUPATH_BASE'), 'QuPathExtensions')).canonicalFile
PathPrefs.userPathProperty().set(userDirectory.absolutePath)

def onFx = { Closure action ->
    def task = new FutureTask(action as Callable)
    Platform.runLater(task)
    task.get(30, TimeUnit.SECONDS)
}
def waitFor = { int seconds, Closure probe ->
    def deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    def result
    while (!(result = onFx(probe)) && System.nanoTime() < deadline)
        Thread.sleep(100)
    result
}
def window = { String title ->
    Window.windows.find { it instanceof Stage && it.showing && it.title == title }
}
def startup = new FutureTask({
    Platform.setImplicitExit(false)
    QuPathGUI.createInstance(new Stage())
} as Callable)
Platform.startup(startup)

try {
    def gui = startup.get(30, TimeUnit.SECONDS)
    def extension = { String name ->
        def menu = waitFor(30) { gui.getMenu('Extensions', false)?.items?.find { it.text == name } }
        assert menu != null: "$name did not register its Extensions menu"
        menu
    }
    def project = qupath.lib.projects.Projects.createProject(java.nio.file.Files.createTempDirectory("ci-recent").toFile(),BufferedImage.class)
    project.syncChanges()
    def loaderW = extension("CI Workflow").items[0].onAction.class.classLoader
    def workflowType=loaderW.loadClass('qupath.ext.ciworkflow.Workflow')
    def recentType=loaderW.loadClass('qupath.ext.ciworkflow.WorkflowRecent')
    def staging = project.path.parent
    println "STAGING "+staging
    def testImage = new BufferedImage(256,192,BufferedImage.TYPE_INT_RGB)
    def g=testImage.createGraphics()
    g.color=Color.RED;g.fillOval(20,25,120,70);g.dispose()
    def file=staging.resolve("test.png")
    javax.imageio.ImageIO.write(testImage,"PNG",file.toFile())
    def server=qupath.lib.images.servers.ImageServers.buildServer(file.toUri())
    def entry=project.addImage(server.builder)
    entry.setImageName('Sample')
    entry.setThumbnail(testImage)
    entry.saveImageData(new ImageData(server,ImageData.ImageType.FLUORESCENCE))
    def second=staging.resolve("second.png")
    def other=new BufferedImage(256,192,BufferedImage.TYPE_INT_RGB)
    def brush=other.createGraphics()
    brush.color=Color.RED;brush.fillRect(150,90,75,60);brush.dispose()
    javax.imageio.ImageIO.write(other,"PNG",second.toFile())
    def nextServer=qupath.lib.images.servers.ImageServers.buildServer(second.toUri())
    def nextEntry=project.addImage(nextServer.builder)
    nextEntry.setImageName('Sample 2')
    nextEntry.setThumbnail(other)
    nextEntry.saveImageData(new ImageData(nextServer,ImageData.ImageType.FLUORESCENCE))
    project.syncChanges()
    def spec=[version:1,steps:[
        [id:'src',kind:'INPUT',x:20,y:80,settings:[projectImages:[entry,nextEntry].collect{[id:it.getID(),name:it.getImageName()]}]],
        [id:'prep',kind:'IMAGE_PREPARATION',x:310,y:80,settings:[channels:[server.getChannel(0).name],projection:'NONE',crop:'NONE']],
        [id:'measure',kind:'MEASURE_OBJECTS',x:750,y:80],
        [id:'unfinished',kind:'ANALYSIS',x:1040,y:80]],
        links:[[source:'src',target:'prep',port:'IMAGES'],[source:'prep',target:'measure',port:'IMAGES']],
        editor:[boxes:[prep:[preview:true,width:340,extra:35],src:[preview:true,width:219,extra:0]],
        routes:['src/prep/IMAGES':[[x:267,y:60]]],groups:[[title:'Preparation',members:['prep','measure'],collapsed:true]]]]
    def gson=new com.google.gson.Gson()
    def graph=gson.fromJson(gson.toJson(spec),workflowType)
    graph.save(project.path,"Saved A.json")
    def graph2=workflowType.read(project.path,'Saved A.json')
    assert graph2==graph
    assert graph2.through('prep').order()*.id()==['src','prep']
    def layout=loaderW.loadClass('qupath.ext.ciworkflow.CanvasLayout')
    def extended=layout.insert(graph,graph,graph.editor().groups()[0],20d,420d)
    assert extended.steps().size()==6 && extended.links().size()==3
    assert extended.editor().groups().size()==2
    recentType.remember(project.path,'Saved A.json')
    onFx {gui.setProject(project);gui.toolBar.items.find{it.id=='ci-quick-workflow'}.fire()}
    def win=waitFor(12){window('CI Workflow')}
    def web=onFx {win.scene.root.lookup("#workflow-graph")}
    def js={String expr->onFx{web.engine.executeScript(expr)}}
    def click={String selector->js("setTimeout(()=>document.querySelector('${selector}').click(),40);true");Thread.sleep(750)}
    assert waitFor(15){web.opacity==1 && !web.disabled && web.engine.executeScript("document.querySelectorAll('.fold').length")==1}
    onFx { win.scene.root.lookup('#workflow-export-bilayers').fire() }
    def bundleWindow=waitFor(10){window('Export for Bilayers / BIOMERO')}
    onFx {
        assert bundleWindow.owner==win && !bundleWindow.icons.empty
        assert bundleWindow.scene.root.lookupAll('.label').any{it.text==bundleWindow.title && it.graphic}
        assert bundleWindow.scene.lookup('#bilayers-save').graphic
        assert !bundleWindow.scene.lookup('#bilayers-all-wells')
        bundleWindow.hide()
    }
    println 'BILAYERS_EXPORT_DIALOG_OK'
    println "FOLDED "+js("document.querySelector('.fold').innerText")
    assert js("document.querySelectorAll('.route.point').length")==1
    click('.fold .node-tools button')
    assert js("document.querySelectorAll('.fold').length")==0
    assert js("document.querySelector('[data-node=prep]').offsetWidth")==340
    def simulate={String selector,int dx,int dy->
        js("""setTimeout(()=>{
            const b=document.querySelector('${selector}');
            b.setPointerCapture=()=>{};
            const rect=b.getBoundingClientRect();
            const fire=(type,x,y)=>b.dispatchEvent(new PointerEvent(type,{bubbles:true,button:0,clientX:rect.left+x,clientY:rect.top+y}));
            fire('pointerdown',0,0);fire('pointermove',${dx},${dy});fire('pointerup',${dx},${dy});
        },30);true""")
        Thread.sleep(800)
    }
    assert js("document.querySelector('#snap-grid').checked")
    // Enabling by default keeps the exact position of existing off-grid cards.
    assert js("document.querySelector('[data-node=prep]').style.transform")=='translate(310px, 80px)'
    click('#snap-grid')
    def positionOfPrep = { js("document.querySelector('[data-node=prep]').style.transform") }
    def originalPosition=positionOfPrep()
    click('#snap-grid')
    assert positionOfPrep()=='translate(320px, 80px)'
    js("document.querySelector('#zoom-reset').click();for(let i=0;i<8;i++)document.querySelector('#zoom-in').click();true")
    assert js("document.querySelector('#zoom-reset').textContent")=='300%'
    simulate('[data-node=prep] .head',69,116)
    assert positionOfPrep()=='translate(340px, 120px)'
    js("document.querySelector('#zoom-reset').click();true")
    click('#snap-grid')
    simulate('[data-node=prep] .head',7,9)
    assert positionOfPrep()=='translate(347px, 129px)'
    for(int i=0;i<3;i++){onFx{win.scene.lookup('#workflow-undo').fire()};Thread.sleep(410)}
    assert positionOfPrep()==originalPosition
    println 'SNAP_DRAG_300_OK'
    click('#snap-grid')
    def edgeBox={js("""(()=>{
        const n=document.querySelector('[data-node=prep]');
        const pos=new DOMMatrix(getComputedStyle(n).transform);
        return [pos.e,pos.f,pos.e+n.offsetWidth,pos.f+n.offsetHeight].join(',');
    })()""").split(',').collect{it as int}}
    for(def dir:['s','e','nw','se','n','w','ne','sw']){
        for(int delta:[23,-23]){
            def original=edgeBox()
            simulate('[data-node=prep] .resize.'+dir,dir.contains('w')?-delta:delta,dir.contains('n')?-delta:delta)
            def updated=edgeBox()
            ['w','n','e','s'].eachWithIndex{side,i->
                if(dir.contains(side)){
                    assert updated[i]%20==0: "$dir $original -> $updated"
                    assert updated[i]!=original[i]
                }else assert updated[i]==original[i]
            }
        }
    }
    click('#snap-grid')
    println 'SNAP_RESIZE_EIGHT_HANDLES_OK'
    for(def dir:['n','ne','e','se','s','sw','w','nw']){
        def node="document.querySelector('[data-node=prep]')"
        def width=js(node+".offsetWidth")
        def height=js(node+".offsetHeight")
        simulate('[data-node=prep] .resize.'+dir,dir.contains('w')?-8:8,dir.contains('n')?-8:8)
        if(dir.contains('w')||dir.contains('e'))assert js(node+".offsetWidth")>width
        if(dir.contains('n')||dir.contains('s'))assert js(node+".offsetHeight")>height
    }
    assert js("document.querySelectorAll('.eye span,.grip-size,.graph-header').length")==0
    assert js("document.querySelectorAll('.graph-footer #check,.graph-footer .zoom').length")==2
    assert js("document.querySelector('[data-node=prep] .eye .pictogram').offsetWidth")>0
    for(def dir:['ne','nw','se','sw'])assert js("getComputedStyle(document.querySelector('[data-node=prep] .resize.${dir}')).cursor")=="${dir}-resize".toString()
    def originalWidth=js("document.querySelector('[data-node=prep]').offsetWidth")
    simulate('[data-node=prep] .resize.se',2400,2400)
    assert js("document.querySelector('[data-node=prep]').offsetWidth")==1200
    assert js("document.querySelectorAll('.size-outline').length")==0
    onFx{win.fireEvent(new javafx.stage.WindowEvent(win,javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST))}
    assert onFx{win.scene.root.lookup('#workflow-confirm-save')?.visible}
    onFx{win.scene.root.lookup('#workflow-close-prompt').lookupAll('.button').find{it.text=='Cancel'}.fire()}
    assert onFx{win.showing && win.scene.root.lookup('#workflow-close-prompt')==null}
    onFx{win.scene.root.lookup('#workflow-undo').fire()}
    assert waitFor(8){web.engine.executeScript("document.querySelector('[data-node=prep]').offsetWidth")==originalWidth}
    println 'RESIZE_ALL_OK'
    def reconnect={String start,String end,String side,String target->
        js("""setTimeout(()=>{
            const b=document.querySelector('.end-grip.${side}[data-source=${start}][data-target=${end}]');
            const port=document.querySelector('[data-node=${target}] .${side}[data-type=DATA] .socket');
            if(!b||!port)return;
            port.scrollIntoView({block:'center',inline:'center'});
            const r=port.getBoundingClientRect();
            b.setPointerCapture=()=>{};
            const fire=t=>b.dispatchEvent(new PointerEvent(t,{bubbles:true,button:0,clientX:r.left+0.5*r.width,clientY:r.top+0.5*r.height}));
            fire('pointerdown');fire('pointermove');fire('pointerup');
        },40);true""")
        Thread.sleep(800)
    }
    reconnect('prep','measure','output','src')
    assert js("!!document.querySelector('.end-grip[data-source=src][data-target=measure]')")
    onFx {win.scene.root.lookup('#workflow-undo').fire()}
    Thread.sleep(600)
    reconnect('src','prep','input','unfinished')
    def rerouted="document.querySelector('.end-grip[data-source=src][data-target=unfinished]').edge"
    // The old bend remains in the graph. The visible line detours around prep and measure.
    assert js(rerouted+".savedPoints.length")==1
    assert js(rerouted+".savedPoints[0].x")==267
    assert js(rerouted+".points.length")>=2
    assert !js(rerouted+".blocked")
    onFx {win.scene.root.lookup('#workflow-undo').fire()}
    Thread.sleep(600)
    assert js("!!document.querySelector('.end-grip[data-source=src][data-target=prep]')")
    println 'RECONNECT_BOTH_OK'
    def drop={String side,boolean escape->
        js("""setTimeout(()=>{
            const b=document.querySelector('.end-grip.${side}[data-source=src][data-target=prep]');
            if(!b)return;
            b.scrollIntoView({block:'center',inline:'center'});
            const r=b.getBoundingClientRect(),v=document.querySelector('#viewport').getBoundingClientRect();
            const p={x:v.left+20,y:v.top+20};
            b.setPointerCapture=()=>{};
            const fire=(type,x,y)=>b.dispatchEvent(new PointerEvent(type,{bubbles:true,button:0,clientX:x,clientY:y}));
            fire('pointerdown',r.left,r.top);fire('pointermove',p.x,p.y);
            if(${escape})document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));
            fire('pointerup',p.x,p.y);
        },40);true""")
        Thread.sleep(700)
    }
    drop('input',true)
    assert js("!!document.querySelector('.end-grip[data-source=src][data-target=prep]')")
    for(def side:['input','output']){
        drop(side,false)
        assert !js("!!document.querySelector('.end-grip[data-source=src][data-target=prep]')")
        onFx{win.scene.root.lookup('#workflow-undo').fire()}
        Thread.sleep(700)
        assert js("!!document.querySelector('.end-grip[data-source=src][data-target=prep]')")
        assert js("document.querySelectorAll('.route.point').length")==1
    }
    println 'EMPTY_DROP_UNDO_OK'
    // The selection can include a source and an expanded group for moving.
    // Reusable groups still require ungrouped processing steps.
    def selectRect={int x0,int y0,int x1,int y1->
        js("""(()=>{
            const b=document.querySelector('#board'), v=document.querySelector('#viewport');
            const r=b.getBoundingClientRect();
            const capture=v.setPointerCapture;
            v.setPointerCapture=()=>{};
            const fire=(type,x,y)=>b.dispatchEvent(new PointerEvent(type,{bubbles:true,button:0,clientX:r.left+x,clientY:r.top+y}));
            fire('pointerdown',$x0,$y0);fire('pointermove',$x1,$y1);fire('pointerup',$x1,$y1);
            v.setPointerCapture=capture;
        })();true""")
    }
    selectRect(690,51,14,132)
    assert js("document.querySelectorAll('.node.picked').length")==2
    assert js("document.querySelector('.group-selection').disabled")
    def groupView={js("JSON.stringify([...document.querySelectorAll('.node')].map(e=>e.style.transform))")}
    def oldPositions=groupView()
    def atPrep={js("(()=>{const m=new DOMMatrix(getComputedStyle(document.querySelector('[data-node=prep]')).transform);return [m.e,m.f].join(',')})()").split(',').collect{it as double}}
    def prepBefore=atPrep()
    def stationary=js("document.querySelector('[data-node=measure]').style.transform")
    def manualX={js("document.querySelector('.end-grip[data-source=src][data-target=prep]').edge.savedPoints[0].x")}
    assert manualX()==267
    simulate('[data-node=src] .head',23,46)
    assert manualX()==290
    assert js("document.querySelector('[data-node=src]').style.transform")=='translate(43px, 126px)'
    assert atPrep()==[prepBefore[0]+23,prepBefore[1]+46]
    assert js("document.querySelector('[data-node=measure]').style.transform")==stationary
    assert js("document.querySelectorAll('.node.picked').length")==2
    onFx{win.scene.lookup('#workflow-undo').fire()}
    Thread.sleep(700)
    assert groupView()==oldPositions && manualX()==267
    selectRect(5,20,5,20)
    assert js("document.querySelectorAll('.node.picked').length")==0
    println 'SELECTION_TRANSLATION_UNDO_OK'
    simulate('.route.point',18,2)
    assert manualX()!=267 && js("document.querySelector('.end-grip[data-source=src][data-target=prep]').edge.points.some(p=>p.x>272)")
    onFx{win.scene.lookup('#workflow-undo').fire()}
    Thread.sleep(650)
    assert manualX()==267
    println 'ROUTE_DRAG_UNDO_OK'
    click('#snap-grid')
    simulate('.route.point',18,12)
    assert js("document.querySelector('.end-grip[data-source=src][data-target=prep]').edge.savedPoints.every(p=>p.x%20===0&&p.y%20===0)")
    onFx{win.scene.lookup('#workflow-undo').fire()}
    Thread.sleep(500)
    onFx{win.scene.lookup('#workflow-undo').fire()}
    Thread.sleep(530)
    click('#snap-grid')
    println 'ROUTE_GRID_OK'
    simulate('[data-node=prep] .resize.se',38,35)
    assert js("document.querySelector('[data-node=prep]').offsetWidth")>340
    simulate('.new-point',6,35)
    assert js("document.querySelectorAll('.route.point').length")==2
    onFx { win.scene.root.lookup('#workflow-undo').fire() }
    Thread.sleep(600)
    assert js("document.querySelectorAll('.route.point').length")==1
    println 'RESIZE_ROUTE_OK'

    click('[data-node=unfinished] .remove')
    def removePrompt=waitFor(10){window('Remove workflow step')}
    assert removePrompt
    onFx {removePrompt.scene.root.lookupButton(javafx.scene.control.ButtonType.OK).fire()}
    assert waitFor(10){!win.scene.lookup('#workflow-run').disabled}
    onFx{win.scene.lookup('#workflow-run').fire()}
    assert waitFor(75){win.scene.lookup('#workflow-status').text.startsWith('Finished')}
    assert waitFor(10){web.engine.executeScript("document.querySelector('[data-node=prep] .preview img')?.naturalWidth || 0")>0}
    assert waitFor(8){web.engine.executeScript("document.querySelector('[data-node=prep] .preview-nav input')?.max")=='2'}
    assert js("""(()=>{
        const card=document.querySelector('[data-node=prep]');
        const state=card.querySelector('.state'),nav=card.querySelector('.preview-nav');
        const rect=()=>[card.offsetWidth,card.offsetHeight].join(',');
        const initial=rect(), old=state.textContent;
        state.textContent='71% · 11m 3s elapsed · '+('long recording name '.repeat(24));
        const active=rect();
        nav.hidden=true;
        const single=rect();
        nav.hidden=false;
        state.textContent=old;
        return initial===active && active===single && initial===rect();
    })()""")
    onFx{
        def reload=win.scene.lookup('#workflow-reload')
        def results=win.scene.root.lookupAll('.button').find{it.text=='Open results'}
        assert reload.visible && !reload.disabled && results.visible
        def a=reload.localToScene(reload.boundsInLocal), b=results.localToScene(results.boundsInLocal)
        assert b.minX>=a.maxX-2 && b.minX-a.maxX<12 && Math.abs(a.minY-b.minY)<4
    }
    println 'FIXED_PROGRESS_AND_RELOAD_OK'
    def startIndex=js("document.querySelector('[data-node=prep] .preview-nav input').value")
    click('[data-node=prep] .preview-nav button:nth-of-type(2)')
    assert waitFor(12){web.engine.executeScript("document.querySelector('[data-node=src] .preview-nav input')?.value")!=startIndex}
    assert js("document.querySelector('[data-node=src] .preview-nav input').value===document.querySelector('[data-node=prep] .preview-nav input').value")
    println 'LINKED_PREVIEWS_OK'
    onFx{
        win.width=1520
        win.height=880
    }
    Thread.sleep(700)
    if(System.getenv("REPORTDIR")) onFx{
        def fx=win.scene.root.snapshot(null,null)
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(fx,null),"png",new File(System.getenv('REPORTDIR'),'canvas-test.png'))
    }

    click('[data-node=prep] .eye')
    assert js("document.querySelectorAll('[data-node=prep] .preview').length")==0
    onFx{win.scene.root.lookup('#workflow-undo').fire()}
    Thread.sleep(700)
    assert js("document.querySelectorAll('[data-node=prep] .preview').length")==1
    onFx{win.scene.root.lookup('#workflow-redo').fire()}
    Thread.sleep(700)
    assert js("document.querySelectorAll('[data-node=prep] .preview').length")==0
    println 'HISTORY_OK'
    click('[data-node=prep] .eye')
    assert waitFor(8){web.engine.executeScript("document.querySelector('[data-node=prep] .preview img')?.naturalWidth || 0")>0}
    println 'TOGGLE_OK'
    def checkDialog = { title ->
        def dialog = waitFor(8){window(title)}
        assert dialog
        onFx {
            assert !dialog.icons.empty
            assert dialog.scene.root.header.graphic
            dialog.scene.root.lookupButton(javafx.scene.control.ButtonType.CANCEL).fire()
        }
        println "ICONS_OK "+title
    }
    assert js("((b)=>b.textContent==='Insert' && b.scrollWidth<=b.clientWidth)(document.querySelector('.group-tools button'))")
    click('.group-tools button:last-child')
    checkDialog('Insert subworkflow')
    click('[data-node=prep] .node-tools button:nth-child(2)')
    def ctrlPick={id->
        js("document.querySelector('[data-node="+id+"] .head').dispatchEvent(new MouseEvent('click',{bubbles:true,ctrlKey:true}));true")
    }
    assert js("document.querySelectorAll('.pick').length")==0
    assert js("""[...document.querySelectorAll('.eye')].every(b=>{
        const node=b.closest('.node'), r=b.getBoundingClientRect(), box=node.getBoundingClientRect();
        const port=node.querySelector('.socket').getBoundingClientRect();
        return Math.abs((r.left+r.right-box.left-box.right)/2)<1 && Math.abs((r.top+r.bottom-port.top-port.bottom)/2)<2;
    })""")
    ctrlPick('prep')
    ctrlPick('measure')
    assert js("document.querySelectorAll('.node.picked').length")==2
    ctrlPick('measure')
    assert js("document.querySelectorAll('.node.picked').length")==1
    ctrlPick('measure')
    assert js("document.querySelector('.graph-footer .group-selection').offsetWidth>0")
    def keyStep={String key,boolean ctrl->
        js("setTimeout(()=>document.dispatchEvent(new KeyboardEvent('keydown',{key:'"+key+"',ctrlKey:"+ctrl+",bubbles:true,cancelable:true})),25);true")
        Thread.sleep(650)
    }
    def cardCount={js("document.querySelectorAll('.node').length")}
    def linkCount={js("document.querySelectorAll('.end-grip.output').length")}
    def startCards=cardCount(), startLinks=linkCount()
    js("document.querySelector('[data-node=prep]').dispatchEvent(new MouseEvent('contextmenu',{bubbles:true,clientX:440,clientY:120}));true")
    assert js("!document.querySelector('.step-menu').hidden && document.querySelector('.step-menu').innerText.includes('Duplicate')")
    keyStep('Escape',false)
    assert js("document.querySelector('.step-menu').hidden && document.querySelectorAll('.node.picked').length===2")
    keyStep('c',true)
    keyStep('v',true)
    assert cardCount()==startCards+2 && linkCount()==startLinks+1
    assert js("document.querySelectorAll('.node.picked').length")==2
    keyStep('d',true)
    assert cardCount()==startCards+4 && linkCount()==startLinks+2
    keyStep('Delete',false)
    def multiPrompt=waitFor(10){window('Remove workflow steps')}
    assert multiPrompt
    onFx{multiPrompt.scene.root.lookupButton(javafx.scene.control.ButtonType.OK).fire()}
    Thread.sleep(650)
    assert cardCount()==startCards+2 && linkCount()==startLinks+1
    onFx{win.scene.lookup('#workflow-undo').fire()}
    Thread.sleep(550)
    assert cardCount()==startCards+4 && linkCount()==startLinks+2
    2.times{onFx{win.scene.lookup('#workflow-undo').fire()};Thread.sleep(550)}
    assert cardCount()==startCards && linkCount()==startLinks
    println 'COPY_PASTE_DUPLICATE_DELETE_UNDO_OK'
    ctrlPick('prep')
    ctrlPick('measure')
    click('.group-selection')
    checkDialog('Group steps')
    click('[data-node=prep] .bypass')
    assert js("document.querySelectorAll('[data-node=prep] :enabled:not(.bypass)').length")==0
    assert js("document.querySelector('[data-node=prep] .state').textContent")=='Bypassed'
    assert js("document.querySelector('#group-context').hidden")
    onFx{win.scene.lookup('#workflow-run').fire()}
    assert waitFor(30){win.scene.root.lookup('#workflow-status').text.startsWith('Finished') && !web.engine.executeScript("document.querySelector('[data-node=prep] .bypass').disabled")}
    click('[data-node=prep] .bypass')
    assert js("document.querySelector('[data-node=prep] .state').textContent")!='Bypassed'
    assert js("!document.querySelector('[data-node=prep] .settings').disabled")
    println 'BYPASS_RESTORE_OK'
    js("document.querySelector('#zoom-reset').click();true")
    assert js("document.querySelector('#zoom-reset').textContent")=='100%'
    js("for(let i=0;i<5;i++)document.querySelector('#zoom-out').click();true")
    assert js("document.querySelector('#board').classList.contains('overview')")
    assert js("document.querySelectorAll('.route.point').length") == 1
    println 'OVERVIEW_OK'

    // Only delete synthetic snapshots from this test's temporary project.
    def directories=loaderW.loadClass('qupath.ext.ciworkflow.WorkflowRunDirectory')
    def fake=(1..3).collect{n->
        def folder=directories.create(project.path,'Saved A',java.time.Instant.parse("2001-01-0${n}T10:00:00Z"))
        assert folder.startsWith(staging.toRealPath())
        java.nio.file.Files.writeString(folder.resolve('workflow.json'),gson.toJson(graph))
        java.nio.file.Files.createDirectories(folder.resolve('step/sub'))
        java.nio.file.Files.write(folder.resolve('step/sub/result.bin'),new byte[1024*n])
        assert directories.size(folder)==java.nio.file.Files.size(folder.resolve('workflow.json'))+1024*n
        folder
    }
    def chooseTwo={
        onFx {
            def menu=win.scene.root.lookup('#workflow-runs')
            menu.show()
            def item=menu.items.find{it.id=='manage-runs'}
            menu.hide()
            item.fire()
        }
        def manager=waitFor(10){window('Manage runs')}
        assert manager
        def table=onFx{manager.scene.root.lookup('#runs-table')}
        assert waitFor(10){table.items.every{row->table.columns[3].getCellData(row)>0}}
        onFx{
            assert !manager.icons.empty && manager.scene.root.header.graphic
            def remove=manager.scene.root.lookup('#runs-delete-selected')
            assert remove.disabled
            def stamps=fake.take(2).collect{it.fileName.toString().replace('_',' ')}
            for(def row:table.items)if(stamps.contains(table.columns[1].getCellData(row)))
                table.columns[0].getCellObservableValue(row).value=true
            assert manager.scene.root.lookup('#runs-selected-size').text.startsWith('2 selected')
            remove.fire()
        }
        def question=waitFor(10){window('Delete runs')}
        assert question
        assert onFx{question.scene.root.lookup('#runs-confirm-dates').items.size()==2 &&
                    !question.scene.root.lookup('#runs-confirm-images')}
        question
    }
    def cancel=chooseTwo()
    onFx{cancel.scene.root.lookupButton(javafx.scene.control.ButtonType.CANCEL).fire()}
    assert waitFor(10){!web.disabled}
    assert fake.every{it.toFile().exists()}
    def confirm=chooseTwo()
    onFx{confirm.scene.root.lookupAll('.button').find{it.text=='Delete runs'}.fire()}
    assert waitFor(10){!web.disabled && !fake[0].toFile().exists() && !fake[1].toFile().exists()}
    assert fake[2].toFile().exists() && project.imageList.size()>=2
    println 'RUN_SIZES_AND_BATCH_DELETE_OK'
    onFx{win.hide()}
    println 'EDITOR_OK'
} catch(Throwable t) {
    t.printStackTrace()
    throw t
} finally {
    try { onFx { Window.windows.toList().reverseEach { it.hide() } } }
    finally { Platform.exit() }
}
