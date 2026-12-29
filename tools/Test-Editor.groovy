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

def userDirectory = new File(System.getenv('QUPATH_BASE'), 'QuPathExtensions').canonicalFile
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
    def memory=loaderW.loadClass('qupath.ext.ciworkflow.RunMemory')
    spec.steps[1].settings.channels=['Changed']
    def different=gson.fromJson(gson.toJson(spec),workflowType)
    assert memory.key(graph,graph.step('prep'))!=memory.key(different,different.step('prep'))
    // Forks share a saved object hierarchy, but each step has its own identity.
    def branchModel=staging.resolve('weights.bin')
    java.nio.file.Files.write(branchModel,new byte[2])
    def branchSpec=[version:1,steps:[
        [id:'src',kind:'INPUT',x:10,y:10,settings:[deleteDetections:true]],
        [id:'a',kind:'SEGMENTATION',x:240,y:10,settings:[model:branchModel.toString()]],
        [id:'b',kind:'SEGMENTATION',x:240,y:250,settings:[model:branchModel.toString()]],
        [id:'m',kind:'EXTRA_MEASUREMENTS',x:520,y:80,settings:[shape:true]]],
        links:[[source:'src',target:'a',port:'IMAGES'],[source:'src',target:'b',port:'IMAGES'],
               [source:'a',target:'m',port:'OBJECTS'],[source:'b',target:'m',port:'OBJECTS']]]
    def fork=gson.fromJson(gson.toJson(branchSpec),workflowType)
    def cache=memory.getDeclaredConstructor().with{setAccessible(true);newInstance()}
    def ctor=loaderW.loadClass('qupath.ext.ciworkflow.RunMemory$Pass').declaredConstructors.first()
    ctor.setAccessible(true)
    def inputs=[entry,nextEntry]
    def seed={
        def first=ctor.newInstance(cache,fork.through('a'),project,fork,'Example')
        assert !first.resume(inputs)
        first.store(fork.step('a'),inputs,inputs)
        first.publish()
        ctor.newInstance(cache,fork.through('b'),project,fork,'Example')
    }
    def right=seed()
    assert right.resume(inputs)
    assert right.retained()*.id()==['a']
    right.store(fork.step('b'),inputs,inputs)
    right.publish()
    def combined=ctor.newInstance(cache,fork,project,fork,'Example')
    assert combined.resume(inputs)
    for(def id:['a','b'])assert combined.get(fork.step(id),inputs)==inputs
    assert !combined.get(fork.step('m'),inputs)
    assert !seed().resume(inputs.reverse())
    def changedGroup=seed()
    nextEntry.metadata.put('Image group','Different')
    assert !changedGroup.resume(inputs)
    nextEntry.metadata.remove('Image group')
    def changedModel=seed()
    java.nio.file.Files.write(branchModel,new byte[3])
    assert !changedModel.resume(inputs)
    def changedConfig=seed()
    fork.step('a').settings().addProperty('expansion',6)
    assert !changedConfig.resume(inputs)
    def dirs=loaderW.loadClass('qupath.ext.ciworkflow.WorkflowRunDirectory')
    def checkpoint=dirs.create(project.path,'Example',java.time.Instant.now())
    java.nio.file.Files.writeString(checkpoint.resolve('workflow.json'),gson.toJson(fork))
    def writer=ctor.newInstance(cache,fork.through('a'),project,fork,'Example')
    writer.begin(false)
    assert !writer.resume(inputs)
    writer.store(fork.step('a'),inputs,inputs)
    writer.persist(checkpoint)
    def reader=ctor.newInstance(cache,fork.through('b'),project,fork,'Example')
    reader.begin(true)
    assert reader.resume(inputs)
    assert reader.retained()*.id()==['a']
    def modified=dirs.create(project.path,'Example',java.time.Instant.now())
    java.nio.file.Files.writeString(modified.resolve('workflow.json'),gson.toJson(fork))
    reader.persist(modified)
    java.nio.file.Files.writeString(modified.resolve('reuse-v1.json'),'{}')
    def invalid=ctor.newInstance(cache,fork,project,fork,'Example')
    invalid.begin(true)
    assert !invalid.resume(inputs)
    println 'OBJECT_BRANCH_CACHE_OK'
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
    assert js("document.querySelector('[data-node=prep] .until .pictogram').offsetWidth")>=18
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
            const port=document.querySelector('[data-node=${target}] .${side}[data-type=IMAGES] .socket');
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
    assert js("!!document.querySelector('.end-grip[data-source=src][data-target=unfinished]')")
    assert js("document.querySelectorAll('.route.point').length")==1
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
    simulate('[data-node=prep] .resize.se',38,35)
    assert js("document.querySelector('[data-node=prep]').offsetWidth")>340
    simulate('.new-point',6,35)
    assert js("document.querySelectorAll('.route.point').length")==2
    onFx { win.scene.root.lookup('#workflow-undo').fire() }
    Thread.sleep(600)
    assert js("document.querySelectorAll('.route.point').length")==1
    println 'RESIZE_ROUTE_OK'

    onFx{win.scene.root.lookup('#workflow-reuse').selected=true}
    assert waitFor(8){web.engine.executeScript("!document.querySelector('[data-node=prep] .until').disabled")}
    click('[data-node=prep] .until')
    println 'PROGRESS '+onFx{win.scene.root.lookup('#workflow-status').text}
    println 'STATUS '+onFx{win.scene.root.lookup('#workflow-status').text};assert waitFor(75){win.scene.root.lookup('#workflow-status').text.startsWith('Finished')||win.scene.root.lookup('#workflow-status').text.startsWith('Failed')}
    println "RUN1 "+onFx{win.scene.root.lookup('#workflow-status').text}

    assert waitFor(10){web.engine.executeScript("document.querySelector('[data-node=prep] .preview img')?.naturalWidth || 0")>0}
    assert waitFor(8){web.engine.executeScript("!document.querySelector('[data-node=prep] .until').disabled")}
    click('[data-node=prep] .until')
    println 'PROGRESS '+onFx{win.scene.root.lookup('#workflow-status').text}
    assert waitFor(30){web.engine.executeScript("document.querySelector('[data-node=prep] .state').textContent")=='Cached'}
    println 'CACHE_OK'
    assert waitFor(8){web.engine.executeScript("document.querySelector('[data-node=prep] .preview-nav input')?.max")=='2'}
    def startIndex=js("document.querySelector('[data-node=prep] .preview-nav input').value")
    click('[data-node=prep] .preview-nav button:nth-of-type(2)')
    assert waitFor(12){web.engine.executeScript("document.querySelector('[data-node=src] .preview-nav input')?.value")!=startIndex}
    assert js("document.querySelector('[data-node=src] .preview-nav input').value===document.querySelector('[data-node=prep] .preview-nav input').value")
    println 'LINKED_PREVIEWS_OK'
    def before=project.imageList.size()
    assert file.toFile().setLastModified(System.currentTimeMillis()+1000)
    assert waitFor(8){web.engine.executeScript("!document.querySelector('[data-node=prep] .until').disabled")}
    click('[data-node=prep] .until')
    println 'PROGRESS '+onFx{win.scene.root.lookup('#workflow-status').text}
    assert waitFor(45){ project.imageList.size()>before && win.scene.root.lookup('#workflow-status').text.startsWith('Finished')}
    println 'INVALIDATED_OK'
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
    click('[data-node=prep] .pick')
    click('[data-node=measure] .pick')
    assert js("document.querySelector('.graph-footer .group-selection').offsetWidth>0")
    click('.group-selection')
    checkDialog('Group steps')
    click('[data-node=prep] .bypass')
    assert js("document.querySelectorAll('[data-node=prep] :enabled:not(.bypass)').length")==0
    assert js("document.querySelector('[data-node=prep] .state').textContent")=='Bypassed'
    assert js("document.querySelector('#group-context').hidden")
    click('[data-node=measure] .until')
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
} finally { Platform.exit() }
