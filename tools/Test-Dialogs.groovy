import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*
import com.google.gson.Gson

import javafx.application.Platform
import javafx.stage.Stage
import javafx.stage.Window
import javafx.scene.control.ButtonType
import javafx.scene.control.Button
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.images.servers.ImageServers
import qupath.lib.projects.Projects

def json = new Gson()
// Use a disposable profile and a fixture from tools/fixture.py. No server login or remote writes.
def root = Path.of(System.getenv('CI_WORKFLOW_TEST'))
def profile = Path.of(System.getenv('CI_WORKFLOW_USER_PATH'))
PathPrefs.userPathProperty().set(profile.toString())
def onFx = { Closure action ->
    def task = new FutureTask(action as Callable); Platform.runLater(task); task.get(35, TimeUnit.SECONDS)
}
def waitFor = { String why, Closure check ->
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150)
    def found
    while (!(found = check()) && System.nanoTime() < deadline) Thread.sleep(150)
    assert found : "Timed out: $why"
    found
}
def startup = new FutureTask({
    Platform.setImplicitExit(false)
    QuPathGUI.createInstance(new Stage())
} as Callable)
Platform.startup(startup)
Process client = null
try {
    def gui = startup.get(30, TimeUnit.SECONDS)

    def folder=Files.createTempDirectory(root,'dialogs-')
    def project=Projects.createProject(folder.toFile(),BufferedImage.class)
    def server=ImageServers.buildServer(root.resolve('two.ome.tif').toUri())
    def entry=project.addImage(server.builder)
    entry.imageName='QA · two channels'
    def data=entry.readImageData()
    data.setImageType(qupath.lib.images.ImageData.ImageType.FLUORESCENCE)
    entry.saveImageData(data)
    project.syncChanges()
    def loader=onFx{
        gui.setProject(project)
        def menu=gui.getMenu('Extensions>CI Workflow',false)
        menu.items.first().onAction.class.classLoader
    }
    def kinds=loader.loadClass('qupath.ext.ciworkflow.Workflow$Kind').enumConstants
    def steps=[];kinds.eachWithIndex{k,i->
        def config=k.name()=='INPUT' ? [projectImages:[[id:entry.ID,name:entry.imageName ]]] : [:]
        steps << [kind:k.name(),id:k.name(),x:20+280*(i%5),y:15+320*(i.intdiv(5)),settings:config]
    }
    def graphDir=Files.createDirectories(folder.resolve('ci-workflows'))
    Files.writeString(graphDir.resolve('Review.json'),json.toJson([version:1,steps:steps,links:[]]))
    project.pixelClassifiers.put('QA threshold',qupath.opencv.ml.pixel.PixelClassifiers.createThresholdClassifier(
        server.pixelCalibration,0,120,qupath.lib.objects.classes.PathClass.fromString('Low'),qupath.lib.objects.classes.PathClass.fromString('High')))
    project.syncChanges()
    loader.loadClass('qupath.ext.ciworkflow.WorkflowRecent').remember(project.path,'Review.json')
    onFx{gui.getMenu('Extensions>CI Workflow',false).items.first().fire()}
    def owner=waitFor('editor'){onFx{Window.windows.find{it instanceof Stage && it.title=='CI Workflow' && it.showing && it.scene.lookup('#workflow-graph')?.opacity==1}}}
    def web=onFx{owner.scene.lookup('#workflow-graph')}
    def js={code->onFx{web.engine.executeScript(code)}}
    assert js("document.querySelectorAll('.node').length")==kinds.length
    onFx{
        owner.width=1300
        owner.height=810
        web.engine.executeScript("document.querySelector('#check').click();true")
    }
    Thread.sleep(300)
    onFx{
        def fx=owner.scene.root.snapshot(null,null)
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(fx,null),'png',root.resolve('check-panel.png').toFile())
        web.engine.executeScript("document.querySelector('#checks-close').click();true")
    }
    def failures=[]
    for(kind in kinds){
        def id=kind.name()
        def existing=onFx{new HashSet(Window.windows)}
        assert js("document.querySelector('[data-node="+id+"] .settings').click();true")
        Stage dialog
        for(int i=0;i<55;i++){
            Thread.sleep(100)
            dialog=onFx{Window.windows.find{it instanceof Stage && it.showing && !existing.contains(it)}}
            if(dialog)break
        }
        try{
            if(!dialog)throw new IllegalStateException("No dialog. "+onFx{owner.scene.lookup("#workflow-status").text})
            Thread.sleep(360)
            onFx{
                def scene=dialog.scene
                scene.root.applyCss()
                scene.root.layout()
                def buttons=scene.root.lookupAll('.button').findAll{it instanceof Button && it.visible}
                def save=buttons.find{it.text?.equalsIgnoreCase('Save step')}
                def cancel=buttons.find{it.text=='Cancel'}
                def logo=scene.root.lookupAll('*').find{node->
                    if(!(node instanceof javafx.scene.image.ImageView || node instanceof javafx.scene.canvas.Canvas || node instanceof javafx.scene.shape.SVGPath))return false
                    def bounds=node.localToScene(node.boundsInLocal)
                    node.visible && bounds.minX<110 && bounds.minY<85 && bounds.width>=16
                }
                def clipped=[save,cancel].any{b->b?.lookup('.text')?.text?.contains('…')}
                if(clipped)println 'CLIPPED '+id
                println "DIALOG "+[id,dialog.title,dialog.icons.size(),logo!=null,save?.graphic!=null,cancel?.graphic!=null,save?.height?.round(),cancel?.height?.round(),dialog.owner==owner].join('|')
                def img=scene.root.snapshot(null,null)
                javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(img,null),'png',root.resolve(id+'.png').toFile())
                if(clipped || dialog.icons.empty || !save?.graphic || !cancel?.graphic || dialog.owner!=owner || !logo || Math.abs(save.height-cancel.height)>1)failures.add(id)
            }
        }catch(Throwable failure){println "ISSUE "+id+" "+failure;failures.add(id)}
        finally{onFx{if(dialog){def b=dialog.scene.root.lookupAll('.button').find{it instanceof Button && it.text=='Cancel'}; if(b)b.fire(); else dialog.hide()}};Thread.sleep(180)}
    }
    println "DIALOG_REVIEW "+failures
    assert failures.empty
    data.server.close()
    server.close()
}finally{
    try{onFx{Window.windows.toList().reverseEach{it.hide()}}}finally{Platform.exit()}
}
