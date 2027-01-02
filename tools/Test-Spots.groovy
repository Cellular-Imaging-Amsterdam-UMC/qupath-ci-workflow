import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*
import com.google.gson.Gson
import javafx.application.Platform
import javafx.stage.Stage
import javafx.stage.Window
import javafx.embed.swing.SwingFXUtils
import javax.imageio.ImageIO
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.gui.prefs.QuPathStyleManager
import qupath.lib.images.servers.ImageServers
import qupath.lib.images.ImageData

def json=new Gson()
def root=Path.of(System.getenv('CI_WORKFLOW_TEST'))
def profile=Path.of(System.getenv('CI_WORKFLOW_USER_PATH'))
PathPrefs.userPathProperty().set(profile.toString())
def onFx = { Closure action -> def task=new FutureTask(action as Callable);Platform.runLater(task);task.get(45, TimeUnit.SECONDS) }
def waitFor={int seconds, Closure condition->
 def deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds)
 def result
 while(!(result=onFx(condition)) && System.nanoTime()<deadline) Thread.sleep(100)
 return result
}
def startup = new FutureTask({
    Platform.setImplicitExit(false)
    def gui=QuPathGUI.createInstance(new Stage())
    def styles=QuPathStyleManager.availableStylesProperty()
    def dark=styles.find{it.name.toLowerCase().contains('dark')}
    assert dark
    QuPathStyleManager.selectedStyleProperty().set(dark)
    dark.setStyle()
    return gui
} as Callable)
Platform.startup(startup)
try{
    def gui=startup.get(60,TimeUnit.SECONDS)
    def folder=Files.createTempDirectory(root,'preview-test-')
    def project=qupath.lib.projects.Projects.createProject(folder.toFile(),BufferedImage)
    def server=ImageServers.buildServer(root.resolve("Moving spots.ome.tif").toUri())
    def entry=project.addImage(server.builder)
    entry.setImageName('Moving spots')
    entry.setThumbnail(qupath.lib.gui.commands.ProjectCommands.getThumbnailRGB(server))
    entry.saveImageData(new ImageData(server,ImageData.ImageType.FLUORESCENCE))
    project.syncChanges()
    def loader=waitFor(25){gui.getMenu('Extensions>CI Workflow',false)?.items?.first()?.onAction?.class?.classLoader}
    def wt=loader.loadClass('qupath.ext.ciworkflow.Workflow')
    def spec=[version:1,steps:[
        [id:'src',kind:'INPUT',x:20,y:25,settings:[projectImages:[[id:entry.ID,name:entry.imageName]]]],
        [id:'detect',kind:'SPOT_DETECTION',x:400,y:25,settings:[prefix:'Reporter',previewFrame:36]],
        [id:'link',kind:'SPOT_TRACKING',x:814,y:25,settings:[prefix:'Reporter',previewFrame:36]]],
        links:[[source:'src',target:'detect',port:'IMAGES'],[source:'detect',target:'link',port:'OBJECTS']],
        editor:[boxes:[src:[preview:true,width:324,extra:120],detect:[preview:true,width:358,extra:145],link:[preview:true,width:358,extra:145]],routes:[:],groups:[]]]
    def wrong=json.fromJson(json.toJson(spec),wt)
    wrong.steps()[2].settings().addProperty('channel',2)
    assert wrong.issues()['link'].any{it.level()=='error'}
    def graph=json.fromJson(json.toJson(spec),wt)
    graph.save(project.getPath(),'Moving spots.json')
    loader.loadClass('qupath.ext.ciworkflow.WorkflowRecent').remember(project.path,'Moving spots.json')
    onFx{gui.setProject(project);gui.getMenu('Extensions>CI Workflow',false).items.first().fire()}
    def owner=waitFor(30){Window.windows.find{it instanceof Stage && it.title=='CI Workflow' && it.showing && it.scene.lookup('#workflow-graph')?.opacity==1}}
    assert owner
    onFx{owner.width=1640;owner.height=925;owner.centerOnScreen()}
    Thread.sleep(1100)
    def js={code->onFx{owner.scene.lookup('#workflow-graph').engine.executeScript(code)}}
    def click={sel->js("setTimeout(()=>document.querySelector('"+sel+"').click(),25);true");Thread.sleep(570)}
    def snap={stage,name->
        Thread.sleep(550)
        onFx {
          def img=stage.scene.root.snapshot(null,null)
          ImageIO.write(SwingFXUtils.fromFXImage(img,null),'png',root.resolve(name+".png").toFile())
          println("CAPTURE_OK "+name)
        }
    }
    def checkJS={code->owner.scene.lookup('#workflow-graph')?.engine?.executeScript('Boolean('+code+')')}
    assert js("document.querySelectorAll('[data-node=detect] .settings').length")==1
    assert js("document.querySelectorAll('[data-node=link] .settings').length")==1
    onFx{owner.scene.lookup('#workflow-run').fire()}
    assert waitFor(90){owner.scene.lookup('#workflow-status').text.startsWith('Finished')||owner.scene.lookup('#workflow-status').text.startsWith('Failed')}
    println 'STATE '+onFx{owner.scene.lookup('#workflow-status').text}
    assert onFx{owner.scene.lookup('#workflow-status').text.startsWith('Finished')}
    for(key in ['detect','link']){
        assert waitFor(15){checkJS("document.querySelector('[data-node="+key+"] .preview img')?.naturalWidth>100")}
    }

    def both={int t->
        checkJS("Array.from(document.querySelectorAll('.spot-position')).filter(b=>b.textContent==='"+t+" / 60').length===2")
    }
    def same={->
        checkJS("new Set([...document.querySelectorAll('.spot-position')].map(b=>b.textContent)).size===1")
    }
    def syncButtons={boolean active->
        checkJS("Array.from(document.querySelectorAll('.spot-play')).filter(b=>b.getAttribute('aria-pressed')==='"+active+"').length===2")
    }
    assert waitFor(8){both(36)}
    for(def pair:[['detect','link'],['link','detect']]){
        def a="[data-node="+pair[0]+"] ",b="[data-node="+pair[1]+"] "
        click(a+'.spot-play')
        assert waitFor(10){syncButtons(true)&&same()&&!both(36)}
        click(b+'.spot-play')
        assert waitFor(8){syncButtons(false)&&same()}
        Thread.sleep(400)
        def pausedAt=js("document.querySelector('"+a+".spot-position').textContent")
        Thread.sleep(400)
        assert js("document.querySelector('"+b+".spot-position').textContent")==pausedAt
        def seekBoth={String sel,int t->js("(()=>{const s=document.querySelector('"+sel+".spot-time');s.value="+t+";s.dispatchEvent(new Event('input'));return true})()")}
        seekBoth(a,1)
        assert waitFor(8){both(1)}
        seekBoth(b,60)
        assert waitFor(8){both(60)}
        click(a+'.spot-play')
        assert waitFor(8){same()&&!both(60)}
        click(b+'.spot-play')
        seekBoth(b,36)
        assert waitFor(8){both(36)&&syncButtons(false)}
        println 'BIDIRECTIONAL_CARD_SYNC_OK '+pair
    }
    for(def key:['detect','link']){
        def sel="[data-node="+key+"] "
        def pos="document.querySelector('"+sel+".spot-position').textContent"
        def seek={int t->js("(()=>{let s=document.querySelector('"+sel+".spot-time');s.value="+t+";s.dispatchEvent(new Event('input'));return true})()")}
        assert js(pos)=='36 / 60'
        click(sel+'.spot-play')
        assert waitFor(8){checkJS(pos+"!=='36 / 60'")}
        click(sel+'.spot-play')
        def paused=js(pos)
        Thread.sleep(400)
        assert js(pos)==paused
        [12,25,51,60].each{seek(it)}
        assert waitFor(8){checkJS(pos+"==='60 / 60'")}
        click(sel+'.spot-play')
        assert waitFor(8){checkJS(pos+"!=='60 / 60'")}
        click(sel+'.spot-play')
        seek(36)
        assert waitFor(8){checkJS(pos+"==='36 / 60'")}
        assert js("document.querySelector('"+sel+".preview img').naturalWidth===320")
        println "CARD_PLAYBACK_OK "+key
    }
    def before=entry.readHierarchy().getDetectionObjects()
    def linked=before.findAll{it.measurementList.containsKey('Tracking: Track ID') && it.ROI.isArea()}
    def ids=linked.collect{it.measurementList.get('Tracking: Track ID')}.toSet()
    println "RESULTS "+ids.size()+" "+linked.size()+" trails="+before.count{it.ROI.isLine()}
    assert ids.size()==16 && linked.size()==960
    click('#zoom-reset')
    click('[data-node=detect] .spot-play')
    assert waitFor(8){syncButtons(true)&&same()}
    snap(owner,'spot-workflow')
    click('[data-node=link] .spot-play')
    js("(()=>{const s=document.querySelector('[data-node=detect] .spot-time');s.value=36;s.dispatchEvent(new Event('input'));return true})()")
    assert waitFor(8){both(36)&&syncButtons(false)}
    5.times{click('#zoom-out')}
    assert js("document.querySelector('#board').classList.contains('overview')")
    snap(owner,'spot-overview')
    click('#zoom-reset')
    for(def key:['detect','link']){
        click("[data-node="+key+"] .settings")
        def setup=waitFor(10){Window.windows.find{it instanceof Stage && it.showing && it.scene.lookup('#spot-preview')}}
        assert setup && onFx{!setup.icons.empty}
        println 'SETTINGS '+onFx{setup.title}
        onFx{setup.scene.lookup('#spot-preview').fire()}
        assert waitFor(20){!setup.scene.lookup('#spot-preview').disabled}
        println 'DIALOG '+onFx{setup.scene.root.lookupAll('.label').collect{it.text}.join(' ')}
        assert onFx{setup.scene.lookup('#spot-image')?.image?.width==320}
        assert onFx{
            def help=setup.scene.lookup('#workflow-step-help')
            help && help.graphic && help.contentDisplay.name()=='GRAPHIC_ONLY' && help.tooltip && help.accessibleText.contains('Help')
        }
        def slider=onFx{setup.scene.lookup('#spot-time')}
        def play=onFx{setup.scene.lookup('#spot-play')}
        def frame={setup.scene.lookup('#spot-position').text}
        assert onFx{frame()=='36 / 60' && !play.disabled}
        def initial=onFx{setup.scene.lookup('#spot-image').image}
        onFx{play.fire()}
        assert waitFor(5){frame()!='36 / 60' && initial!=setup.scene.lookup('#spot-image').image}
        onFx{play.fire()}
        Thread.sleep(200)
        def paused=onFx{frame()}
        Thread.sleep(300)
        assert onFx{frame()==paused}
        onFx{[2,59,15,1,60].each{slider.value=it}}
        assert waitFor(8){frame()=='60 / 60' && both(60)}
        onFx{play.fire()}
        assert waitFor(8){frame()!='60 / 60'}
        onFx{play.fire();slider.value=36}
        assert waitFor(5){frame()=='36 / 60' && setup.scene.lookup('#spot-previewFrame').text=='36'}
        snap(setup,'spot-'+key)
        println "DIALOG_PLAYBACK_OK "+key
        if(key=='detect'){
            onFx{setup.scene.lookup('#spot-support').text='14';setup.scene.root.lookupAll('.button').find{it.text=='Save step'}.fire()}
            assert onFx{setup.showing}
            onFx{setup.scene.lookup('#spot-support').text='9'}
            assert onFx{slider.disabled && play.disabled && !setup.scene.lookup('#spot-image').image}
            onFx{setup.scene.lookup('#spot-threshold').text='100';setup.scene.lookup('#spot-preview').fire()}
            assert waitFor(20){!setup.scene.lookup('#spot-preview').disabled}
            assert onFx{setup.scene.lookup('#spot-status').text.contains('0 spots')}
            onFx{setup.scene.lookup('#spot-threshold').text='4'}
        }
        onFx{setup.scene.root.lookupAll('.button').find{it.text=='Save step'}.fire()}
        assert waitFor(5){!setup.showing}
    }

    def dialogs=[]
    for(String key:['detect','link']){
        click("[data-node="+key+"] .settings")
        def dlg=waitFor(10){Window.windows.find{it instanceof Stage && it.showing && !dialogs.contains(it) && it.scene.lookup('#spot-preview')}}
        assert dlg
        dialogs<<dlg
        onFx{dlg.scene.lookup('#spot-preview').fire()}
        assert waitFor(45){!dlg.scene.lookup('#spot-play').disabled}
    }
    def allAt={int t->both(t)&&dialogs.every{it.scene.lookup('#spot-position').text==t+' / 60'}}
    onFx{dialogs[0].scene.lookup('#spot-time').value=4}
    assert waitFor(8){allAt(4)}
    onFx{dialogs[1].scene.lookup('#spot-play').fire()}
    assert waitFor(10){syncButtons(true)&&dialogs.every{it.scene.lookup('#spot-position').text!='4 / 60'}}
    onFx{dialogs[0].scene.lookup('#spot-play').fire()}
    assert waitFor(8){syncButtons(false)&&allAt((int)dialogs[0].scene.lookup('#spot-time').value)}
    click('[data-node=detect] .spot-play')
    assert waitFor(10){dialogs.every{it.scene.lookup('#spot-play').accessibleText=='Pause preview'}}
    onFx{dialogs[1].scene.lookup('#spot-time').value=17}
    assert waitFor(10){allAt(17)&&syncButtons(false)}
    println 'CARDS_AND_DIALOGS_SYNC_OK'
    dialogs.reverseEach{dlg->
        onFx{dlg.scene.root.lookupAll('.button').find{it.text=='Cancel'}.fire()}
        assert waitFor(5){!dlg.showing}
    }
    def after=entry.readHierarchy().getDetectionObjects()
    assert before*.ID.toSet()==after*.ID.toSet()
    println 'SPOT_DIALOG_AND_PREVIEWS_OK'
}catch(Throwable ex){ex.printStackTrace();println("EDITOR_CRASH "+ex)}finally{
    try{onFx{Window.windows.toList().reverseEach{it.hide()}}}finally{Platform.exit()}
}
