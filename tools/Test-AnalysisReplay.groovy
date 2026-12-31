// Run in a separate QuPath script process with CI Workflow, CI Analysis and QUPATH_FULL_PYTHON.
// This fixture creates a temporary project and a four-region image. It never uses the active project.
import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*
import com.google.gson.Gson
import com.google.gson.JsonObject
import javafx.application.Platform
import javafx.stage.Stage
import javafx.stage.Window
import javafx.scene.control.Button
import javafx.scene.control.DialogPane
import javafx.embed.swing.SwingFXUtils
import javax.imageio.ImageIO
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.gui.prefs.QuPathStyleManager
import qupath.lib.images.servers.ImageServers
import qupath.lib.images.ImageData
import qupath.lib.projects.ProjectIO

def json=new Gson()
def root=Files.createTempDirectory('ci-analysis-replay-')
def profile=Path.of(System.getenv('CI_WORKFLOW_USER_PATH') ?: Path.of(System.getenv('QUPATH_BASE'),'QuPathExtensions').toString())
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
    def folder=Files.createDirectories(root.resolve('project'))
    def make=new ProcessBuilder(System.getenv('QUPATH_FULL_PYTHON'),'-c','''import numpy as np,tifffile,sys
y,x=np.mgrid[:400,:400]
mat=np.zeros((2,400,400),np.uint16)
for a,b in [(100,100),(300,100),(100,300),(300,300)]:
    mat[0,(x-a)**2+(y-b)**2<32**2]=6500
tifffile.imwrite(sys.argv[1],mat,ome=True,photometric='minisblack',metadata={'axes':'CYX','Channel':{'Name':['Signal','DNA']},'PhysicalSizeX':0.5,'PhysicalSizeY':0.5,'PhysicalSizeXUnit':'µm','PhysicalSizeYUnit':'µm'})
''',root.resolve("Fluorescence sample.ome.tif").toString()).inheritIO().start()
    assert make.waitFor()==0
    def project=qupath.lib.projects.Projects.createProject(folder.toFile(),BufferedImage)
    def server=ImageServers.buildServer(root.resolve("Fluorescence sample.ome.tif").toUri())
    def entry=project.addImage(server.builder)
    entry.setImageName('Fluorescence sample')
    entry.setThumbnail(qupath.lib.gui.commands.ProjectCommands.getThumbnailRGB(server))
    entry.saveImageData(new ImageData(server,ImageData.ImageType.FLUORESCENCE))
    project.syncChanges()
    def loader=waitFor(25){gui.getMenu('Extensions>CI Workflow',false)?.items?.first()?.onAction?.class?.classLoader}
    def wt=loader.loadClass('qupath.ext.ciworkflow.Workflow')
    def step=[channel:'Signal',method:'MANUAL',threshold:2300,histogramMin:350,minimumThreshold:1200,
       downsample:1,growFraction:0.65,closeRadius:4,openRadius:2,minimumArea:250,minimumSeedArea:35,
       fillHoles:true,className:'Signal region',replacePrevious:true,stopIfEmpty:true,exclusiveRegions:true,storeOutline:true]
    def scriptText="""from pathlib import Path
import sys,json,time
from PIL import Image
out=Path(sys.argv[1]).parent/'output'
out.mkdir(exist_ok=True)
assert len(list(__import__('csv').DictReader(open(Path(sys.argv[1]).parent / json.loads(Path(sys.argv[1]).read_text())['sources']['annotations']['path'],encoding='utf-8-sig'),delimiter=chr(9))))==4
print('CI_PROGRESS 35 Measuring signal in four regions',flush=True)
time.sleep(3)
if Path(r'${folder.resolve('failure.flag')}').exists():
    sys.tracebacklimit=0
    raise ValueError('Signal channel is missing from the test image')
items=[]
for i, (name, color) in enumerate([('signal.png','#157766'),('second.png','#364692'),('third.png','#ca6133')]):
    Image.new('RGB',(2000,1200),color).save(out/name)
    items.append({'kind':'plot','path':name,'title':f'Example {i+1}'})
(out/'results.json').write_text(json.dumps({'version':1,'items':items}))
"""
    def spec=[version:1,steps:[
        [id:'src',kind:'INPUT',x:20,y:20,settings:[projectImages:[[id:entry.ID,name:entry.imageName]]]],
        [id:'classify',kind:'CHANNEL_THRESHOLD',x:405,y:20,settings:step],
        [id:'measure',kind:'MEASURE_OBJECTS',x:405,y:540,settings:[shape:true,intensity:true]],
        [id:'analysis',kind:'ANALYSIS',x:820,y:20,settings:[annotations:true,detections:false,scriptName:'Signal.py',script:scriptText.toString()]],
        [id:'saved',kind:'SAVE_RESULTS',x:820,y:540,settings:[plots:true,tables:true,images:true]]],
        links:[[source:'src',target:'classify',port:'IMAGES'],[source:'classify',target:'measure',port:'OBJECTS'],[source:'measure',target:'analysis',port:'MEASUREMENTS'],[source:'analysis',target:'saved',port:'RESULTS']],
        editor:[boxes:[src:[preview:true,width:340,extra:116],classify:[preview:true,width:360,extra:106],measure:[preview:false,width:360,extra:0],analysis:[preview:true,width:424,extra:124],saved:[preview:true,width:418,extra:0]],routes:[:],groups:[]]]
    def graph=json.fromJson(json.toJson(spec),wt)
    graph.save(project.getPath(),'Signal example.json')
    loader.loadClass('qupath.ext.ciworkflow.WorkflowRecent').remember(project.path,'Signal example.json')
    onFx{gui.setProject(project);gui.getMenu('Extensions>CI Workflow',false).items.first().fire()}
    def owner=waitFor(30){Window.windows.find{it instanceof Stage && it.title=='CI Workflow' && it.showing && it.scene.lookup('#workflow-graph')?.opacity==1}}
    assert owner
    onFx{owner.width=1730;owner.height=1130;owner.centerOnScreen()}
    Thread.sleep(1100)
    def checkJS={code->owner.scene.lookup('#workflow-graph')?.engine?.executeScript('Boolean('+code+')')}
    def readable="(()=>{let i=document.querySelector('[data-node=analysis] .preview img');return !!(i&&i.getAttribute('src')&&i.complete&&i.naturalWidth&&!i.hidden)})()"
    def findWindow={waitFor(25){Window.windows.find{it instanceof Stage && it.title=='CI Workflow' && it.showing && it.scene.lookup('#workflow-graph')?.opacity==1}}}
    def status={onFx{owner.scene.lookup('#workflow-status').text}}
    def rerun={owner.scene.lookup('#workflow-rerun-analysis')}
    def recoverWindow={
       def prev=owner,oldWeb=onFx{owner.scene.lookup('#workflow-graph')}
       onFx{gui.getMenu('Extensions>CI Workflow',false).items.find{it.id=='ci-workflow-recover'}.fire()}
       owner=findWindow()
       assert owner && owner!=prev && onFx{owner.scene.lookup('#workflow-graph')!=oldWeb && !prev.showing}
       assert waitFor(8){checkJS("document.querySelectorAll('.node').length===5")}
       println 'REPLACED_NATIVE_STAGE_OK'
    }
    assert onFx{rerun().disabled}
    onFx{owner.scene.lookup('#workflow-run').fire()}
    assert waitFor(40){owner.scene.lookup('#workflow-status').text.contains('Measuring signal in four regions')||owner.scene.lookup('#workflow-status').text.startsWith('Failed')}
    println 'ACTIVE '+status()
    recoverWindow()
    assert waitFor(30){owner.scene.lookup('#workflow-status').text.startsWith('Finished')}
    assert waitFor(12){!rerun().disabled && checkJS(readable)}

    // Two clicks spanning the navigation debounce must arrive at the third plot.
    def canvas=onFx{owner.scene.lookup('#workflow-graph')}
    def act={code->onFx{canvas.engine.executeScript(code+';true')}}
    def pageReady={page->checkJS(readable+" && document.querySelector('[data-node=analysis] .field-name').textContent==='Example "+page+"'")}
    assert waitFor(10){pageReady(1)}
    2.times{
        act("document.querySelector('[data-node=analysis] .preview-nav button:nth-of-type(2)').click()")
        Thread.sleep(140)
    }
    assert waitFor(10){pageReady(3)}
    act("""(()=>{
      const b=document.querySelector('[data-node=analysis] .resize.se'),r=b.getBoundingClientRect();
      b.setPointerCapture=()=>{};
      const fire=(type,d)=>b.dispatchEvent(new PointerEvent(type,{bubbles:true,button:0,buttons:type==='pointerup'?0:1,
        pointerId:6,pointerType:'mouse',clientX:r.left+d,clientY:r.top+d}));
      fire('pointerdown',0);fire('pointermove',550);
      window.releaseCorner=()=>fire('pointerup',550);
    })()""")
    assert waitFor(5){checkJS("document.querySelector('.size-outline')")}
    act('window.releaseCorner()')
    assert waitFor(10){pageReady(3) && checkJS("document.querySelector('[data-node=analysis] .preview img').naturalWidth>720")}
    assert onFx{owner.scene.lookup('#workflow-graph')==canvas && owner.showing}
    onFx{owner.scene.lookup('#workflow-undo').fire()}
    assert waitFor(8){checkJS("document.querySelector('[data-node=analysis]').offsetWidth===424")}
    println 'RESIZE_AND_PAGE_OK'

    def dirs={Files.list(folder.resolve('ci-workflows/Signal example/runs')).withCloseable{stream->stream.sorted().toList()}}
    def full=dirs().first()
    println 'FULL_OK '+full
    def saved=Files.readAllBytes(folder.resolve('data/1/data.qpdata'))
    def checkRun={
       assert waitFor(20){owner.scene.lookup('#workflow-status').text.startsWith('Finished')||owner.scene.lookup('#workflow-status').text.startsWith('Failed')}
       println 'STATUS '+status()
       assert status().startsWith('Finished')
       assert waitFor(15){checkJS(readable)}
       def last=dirs().last()
       assert Files.isRegularFile(last.resolve('analysis-only.txt')) && !Files.exists(last.resolve('classify'))
       assert Files.isRegularFile(last.resolve('saved/results/results.json'))
       assert Arrays.equals(saved,Files.readAllBytes(folder.resolve('data/1/data.qpdata')))
       assert Files.readString(last.resolve('analysis-only.txt')).contains(full.fileName.toString())
       assert !onFx{rerun().disabled}
       println 'REPLAY_OK '+last
    }
    onFx{rerun().fire()};Thread.sleep(600)
    assert waitFor(18){owner.scene.lookup('#workflow-status').text.contains('Measuring signal in four regions')}

    checkRun()
    onFx{owner.hide()};Thread.sleep(1450)
    def reopen={
      json.fromJson(json.toJson(spec),wt).save(project.path,'Signal example.json')
      onFx{gui.getMenu('Extensions>CI Workflow',false).items.first().fire()}
      owner=findWindow()
      assert owner
      Thread.sleep(950)
    }
    spec.steps[3].settings.script=scriptText.toString().replace('signal.png','changed.png').replace('Measuring signal in four regions','Replotting the saved measurements')
    // Changing the project after the full run must not change the archived input.
    def changed=entry.readImageData()
    changed.hierarchy.clearAll()
    onFx{entry.saveImageData(changed)}
    saved=Files.readAllBytes(folder.resolve('data/1/data.qpdata'))
    reopen()
    assert waitFor(12){!rerun().disabled}
    onFx{rerun().fire()};Thread.sleep(750)
    checkRun()
    assert Files.readString(dirs().last().resolve('saved/results/results.json')).contains('changed.png')
    assert entry.readHierarchy().annotationObjects.size()==0
    println 'EDITED_SCRIPT_COLD_REPLAY_OK'
    onFx{owner.hide()};Thread.sleep(1300)
    spec.steps[1].settings.minimumArea=984
    reopen()
    assert onFx{rerun().disabled}
    println 'STALE_UPSTREAM_BLOCKED_OK'
    println 'EDITOR_OK'
}finally{
    try{onFx{Window.windows.toList().reverseEach{it.hide()}}}finally{Platform.exit()}
}
