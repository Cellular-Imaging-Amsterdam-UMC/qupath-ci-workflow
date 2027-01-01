// Run in a separate QuPath script process with isolated preferences and temporary synthetic data.
import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*
import javafx.application.Platform
import javafx.scene.control.ButtonType
import javafx.stage.Stage
import javafx.stage.Window
import javafx.embed.swing.SwingFXUtils
import javax.imageio.ImageIO
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.gui.prefs.QuPathStyleManager
import qupath.lib.images.servers.ImageServers
import qupath.lib.projects.Projects

def root=Files.createTempDirectory('ci-workflow-removal-')
PathPrefs.userPathProperty().set(System.getenv('CI_WORKFLOW_USER_PATH'))
def fx={Closure action -> def task=new FutureTask(action as Callable);Platform.runLater(task);task.get(30,TimeUnit.SECONDS)}
def await={Closure check ->
    def until=System.nanoTime()+TimeUnit.SECONDS.toNanos(14)
    while(System.nanoTime()<until){
        def result=fx(check)
        if(result)return result
        Thread.sleep(100)
    }
    throw new IOException('Timed out waiting for the editor')
}
def snap={window,name->
    if(!System.getenv('CI_DELETE_CAPTURES'))return
    Thread.sleep(450)
    fx {
        def img=window.scene.root.snapshot(null,null)
        ImageIO.write(SwingFXUtils.fromFXImage(img,null),'png',Path.of(System.getenv('CI_DELETE_CAPTURES'),name+'.png').toFile())
    }
}
def start=new FutureTask({
    Platform.setImplicitExit(false)
    def gui=QuPathGUI.createInstance(new Stage())
    def dark=QuPathStyleManager.availableStylesProperty().find{it.name.toLowerCase().contains('dark')}
    QuPathStyleManager.selectedStyleProperty().set(dark)
    dark.setStyle()
    gui
} as Callable)
Platform.startup(start)
try{
    def gui=start.get(60,TimeUnit.SECONDS)
    def project=Projects.createProject(root.toFile(),BufferedImage)
    def menu=await{gui.getMenu('Extensions>CI Workflow',false)?.items?.first()}
    def loader=menu.onAction.class.classLoader
    def workflow=loader.loadClass('qupath.ext.ciworkflow.Workflow')
    def dirs=loader.loadClass('qupath.ext.ciworkflow.WorkflowRunDirectory')
    def recents=loader.loadClass('qupath.ext.ciworkflow.WorkflowRecent')
    def createImage={path->
        ImageIO.write(new BufferedImage(200,150,BufferedImage.TYPE_BYTE_GRAY),'png',path.toFile())
        ImageServers.buildServer(path.toUri()).withCloseable{server->
            def entry=project.addImage(server.builder)
            entry.setImageName(path.fileName.toString())
            entry
        }
    }
    def original=createImage(root.resolve('Source image.png'))
    def saved='Nuclear measurements.json', other='Other workflow.json'
    def graph=workflow.example()
    for(def file:[other,saved]){
        graph.save(project.path,file)
        recents.remember(project.path,file)
    }
    def paths=(1..3).collect{i->
        def dir=dirs.create(project.path,dirs.name(saved),java.time.Instant.parse("2026-01-0"+i+"T09:00:00Z"))
        assert dir.startsWith(root.toRealPath())
        Files.copy(workflow.file(project.path,saved),dir.resolve('workflow.json'))
        Files.createDirectories(dir.resolve('analysis/tables'))
        Files.writeString(dir.resolve('analysis/tables/results.csv'),'Image,Count\nField,19\n')
        dir
    }
    createImage(paths.first().resolve('Processed image.png'))
    project.syncChanges()
    def openEditor={
        fx{menu.fire()}
        await{Window.windows.find{it instanceof Stage && it.title=='CI Workflow' && it.showing && it.scene.lookup('#workflow-graph')?.opacity==1}}
    }
    fx{gui.setProject(project)}
    def owner=openEditor()
    def ask={boolean capture->
        def runs=fx{owner.scene.lookup('#workflow-runs')}
        fx{runs.show()}
        def action=await{runs.items.find{it.id=='workflow-delete'}}
        assert fx{action.graphic!=null}
        if(capture && System.getenv('CI_DELETE_CAPTURES')){
            def popup=await{Window.windows.find{it.showing && it instanceof javafx.scene.control.ContextMenu && it.items.contains(action)}}
            snap(popup,'delete-workflow-menu')
        }
        fx{runs.hide(); action.fire()}
        def dialog=await{Window.windows.find{it instanceof Stage && it.title=='Delete workflow' && it.showing}}
        assert fx{!dialog.icons.empty && dialog.scene.root.header.graphic &&
            dialog.scene.root.lookupButton(ButtonType.CANCEL).defaultButton && !dialog.scene.lookup('#workflow-confirm-delete').defaultButton}
        dialog
    }
    def answer={dialog,yes->
        fx{(yes ? dialog.scene.lookup('#workflow-confirm-delete') : dialog.scene.root.lookupButton(ButtonType.CANCEL)).fire()}
        await{!owner.scene.lookup('#workflow-graph').disabled}
    }
    assert fx{owner.scene.lookup('#workflow-name').text=='Nuclear measurements'}
    def cancel=ask(true)
    assert fx{cancel.scene.lookup('#runs-confirm-dates').items.size()==3 && cancel.scene.lookup('#runs-confirm-images').items.size()==1}
    snap(cancel,'delete-workflow')
    assert fx{
        ['#runs-confirm-message','#runs-confirm-warning'].every{key->
            def label=cancel.scene.lookup(key)
            label.height>=label.prefHeight(label.width)-1 && label.lookup('.text').text==label.text
        }
    }
    answer(cancel,false)
    assert paths.every{Files.isDirectory(it)} && project.imageList.size()==2 && Files.exists(workflow.file(project.path,saved))
    println 'CANCEL_OK'
    answer(ask(false),true)
    assert paths.every{Files.notExists(it)} && Files.notExists(workflow.file(project.path,saved))
    assert Files.exists(workflow.file(project.path,other)) && project.imageList==[original] && Files.exists(root.resolve('Source image.png'))
    assert recents.read(project.path)==[other]
    assert fx{owner.scene.lookup('#workflow-name').text=='Untitled' && owner.scene.lookup('#workflow-runs').disabled}
    println 'DELETE_WORKFLOW_AND_RUNS_OK'
    fx{owner.hide()}; Thread.sleep(950)
    owner=openEditor()
    assert fx{owner.scene.lookup('#workflow-name').text=='Other workflow'}
    answer(ask(false),true)
    assert Files.notExists(workflow.file(project.path,other)) && recents.read(project.path).empty
    assert project.imageList==[original]
    println 'REOPEN_AND_DELETE_WITHOUT_RUNS_OK'
}finally{
    try{fx{Window.windows.toList().reverseEach{it.hide()}}}finally{Platform.exit()}
}
