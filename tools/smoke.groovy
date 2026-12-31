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
    def projectFolder = Files.createTempDirectory(root, 'project-')
    def project = Projects.createProject(projectFolder.toFile(), BufferedImage.class)
    def originals = (1..2).collect { number ->
        def source = new File(System.getenv('CI_WORKFLOW_LESSONS'), 'resources/QP-ML-Train-Nuclei-Example/R0' + number + '.tif')
        def server = ImageServers.buildServer(source.toURI())
        try {
            def entry = project.addImage(server.getBuilder())
            entry.setImageName(source.name)
            entry
        } finally { server.close() }
    }
    project.syncChanges()
    onFx {
        gui.setProject(project)
        gui.stage.show()
        def all = gui.getMenu('Extensions', false)
        def groups = all.items.findAll { it instanceof javafx.scene.control.Menu && it.text?.startsWith('CI ') }
        println 'CI_MENUS '+groups*.text
        assert groups*.text.containsAll(['CI Workflow','CI Analysis','CI Object Classifier','CI Trackastra','CI Confluence','CI HCS'])
        assert groups*.text.toSet().size()==groups.size()
        def missingIcons=groups.collectMany { group ->
            group.items.findAll { !(it instanceof javafx.scene.control.SeparatorMenuItem) && it.graphic==null }.collect{group.text+' > '+it.text}
        }
        println 'MISSING_ICONS '+missingIcons
        assert missingIcons.empty
        assert groups.every { group -> group.graphic != null && group.items*.text.containsAll(['Open example Groovy script','Open documentation']) }
        println 'WORKFLOW_MENU_ICONS_OK'
        def menu = gui.getMenu('Extensions>CI Workflow', false)
        assert menu?.items?.first()
        menu.items.first().fire()
    }
    def window = waitFor('CI Workflow stage') { onFx { Window.windows.find { it instanceof Stage && it.showing && it.title == 'CI Workflow' } } }
    def graph = onFx { window.scene.root.lookup("#workflow-graph") }
    def nodeCount = waitFor('four rendered Rete cards') {
        String location = onFx { graph.engine.location }
        if (!location?.startsWith('http://127.0.0.1:')) return false
        URI.create(location + 'rendered').toURL().text.trim() == '4'
    }
    assert nodeCount
    assert onFx { !window.icons.isEmpty() }
    onFx {
        def toolbar = window.scene.root.lookup('.workflow-header')
        def commands = toolbar.lookupAll('*').findAll { it instanceof javafx.scene.control.ButtonBase }
        ['New','Open…','Recent','Save','AI Help','Local MCP…','Runs','Auto Arrange'].each { label ->
            def icon = commands.find { it.text == label }?.graphic
            assert icon instanceof javafx.scene.Group && icon.children.any { it instanceof javafx.scene.shape.SVGPath } : label
        }
    }
    waitFor('decoded step and tool pictograms') { onFx {
        graph.engine.executeScript("""
            [...document.querySelectorAll('.pictogram')].every(icon =>
                icon.tagName === 'IMG' && icon.complete && icon.naturalWidth > 0) &&
            [...document.querySelectorAll('.palette-card')].every(card => card.querySelector('img.pictogram'))
        """)
    } }
    println 'WORKFLOW_EDITOR_ICONS_OK'
    onFx {
        def zoomChecks = graph.engine.executeScript("""
            (() => {
              const get = selector => document.querySelector(selector);
              const nodes = [...document.querySelectorAll('.node')];
              const palette = [...document.querySelectorAll('.palette-card')];
              if (nodes.concat(palette).some(node => !node.dataset.category)) return 'uncategorized';
              const order = ['input','prepare','segment','measure','script','analysis','export'];
              let last = -1;
              for (const card of palette) {
                const rank = order.indexOf(card.dataset.category);
                if (rank < 0 || rank < last) return 'palette order';
                if (rank !== last && card.offsetLeft !== palette[0].offsetLeft) return 'mixed category row';
                last = rank;
              }
              const original = get('.node').getBoundingClientRect().width;
              for (let i=0; i<10; i++) get('#zoom-out').click();
              if (get('.node').getBoundingClientRect().width >= original/2) return 'scale';
              if (getComputedStyle(get('.head strong')).visibility !== 'hidden') return 'labels';
              const line = get('svg.wires path');
              if (!line || !line.getAttribute('stroke') || line.getTotalLength()<=0) return 'wires';
              get('#zoom-fit').click();
              get('#zoom-reset').click();
              if(!get('#snap-grid').checked || get('#zoom-in').disabled)return 'initial controls';
              for(let i=0;i<9;i++)get('#zoom-in').click();
              if(get('#zoom-reset').textContent!=='300%' || !get('#zoom-in').disabled)return 'max zoom';
              const enlarged=get('.node').getBoundingClientRect();
              if(Math.abs(enlarged.width-get('.node').offsetWidth*3)>2)return 'zoom scale';
              get('#zoom-reset').click();
              return get('#zoom-reset').textContent === '100%' && !get('#zoom-in').disabled ? 'ok' : 'reset';
            })()
        """)
        assert zoomChecks == 'ok' : zoomChecks
    }
    println 'WORKFLOW_RETE_OK'
    def baseUrl = onFx { graph.engine.location }
    def nativeWindow = { String title ->
        waitFor(title) { onFx { Window.windows.find { it instanceof Stage && it.showing && it.title == title } } }
    }
    def assertLabelsFit = { rootNode, String title ->
        rootNode.applyCss()
        rootNode.layout()
        def clipped = []
        def inspect
        inspect = { node ->
            if (!node.visible || !node.managed) return
            if (node instanceof javafx.scene.control.Labeled && node.text?.strip() &&
                    node.width > 0 && node.height > 0) {
                def displayed = node.lookup('.text')
                if (displayed instanceof javafx.scene.text.Text && displayed.text?.strip() && displayed.text != node.text)
                    clipped << [label:node.text, displayed:displayed.text]
            }
            if (node instanceof javafx.scene.Parent)
                node.childrenUnmodifiable.each { inspect(it) }
        }
        inspect(rootNode)
        assert clipped.isEmpty() : "${title}: ${clipped}"
    }
    def browser = java.net.http.HttpClient.newHttpClient()
    def sendCommand = { List command ->
        def host = URI.create(baseUrl)
        def request = java.net.http.HttpRequest.newBuilder(URI.create(baseUrl + 'command'))
            .header('Origin', host.scheme + '://' + host.authority)
            .header('Content-Type','text/plain')
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.toJson(command))).build()
        assert browser.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode() == 200
    }
    def openImagePicker = {
        sendCommand(['configure','images'])
        nativeWindow('Workflow images')
    }
    def objectCounts = { entry ->
        def image = entry.readImageData()
        try {
            [image.hierarchy.detectionObjects.size(), image.hierarchy.annotationObjects.size()]
        } finally { image.server.close() }
    }
    for (def entry : originals) {
        def image = entry.readImageData()
        try {
            image.setImageType(qupath.lib.images.ImageData.ImageType.FLUORESCENCE)
            def plane = qupath.lib.regions.ImagePlane.getDefaultPlane()
            def area = qupath.lib.objects.PathObjects.createAnnotationObject(
                    qupath.lib.roi.ROIs.createRectangleROI(10, 10, 50, 50, plane))
            def cell = qupath.lib.objects.PathObjects.createCellObject(
                    qupath.lib.roi.ROIs.createRectangleROI(20, 20, 10, 10, plane),
                    qupath.lib.roi.ROIs.createRectangleROI(22, 22, 6, 6, plane), null, null)
            image.hierarchy.addObject(area)
            image.hierarchy.addObjectBelowParent(area, cell, true)
            entry.saveImageData(image)
        } finally { image.server.close() }
    }
    onFx { assert gui.openImageEntry(originals[0]) }
    def setCleanup = { picker, entries, boolean detections, boolean annotations ->
        onFx {
            picker.scene.root.applyCss()
            picker.scene.root.layout()
            picker.scene.lookup('#workflow-image-picker').targetItems.setAll(entries)
            picker.scene.lookup('#workflow-delete-detections').selected = detections
            picker.scene.lookup('#workflow-delete-annotations').selected = annotations
        }
    }
    def picker = openImagePicker()
    onFx {
        assertLabelsFit(picker.scene.root, picker.title)
        assert !picker.icons.empty && picker.scene.root.header?.graphic != null
        assert picker.scene.lookup('#workflow-group-name') != null
        assert !picker.scene.lookup('#workflow-delete-detections').selected
        assert !picker.scene.lookup('#workflow-delete-annotations').selected
    }
    setCleanup(picker, originals, true, true)
    onFx {picker.scene.lookup('#workflow-remember-images').selected = true}
    onFx {
        picker.scene.lookup('#target-list-view').selectionModel.selectAll()
        picker.scene.lookup('#workflow-group-name').editor.text = 'Cancelled group'
        picker.scene.lookup('#workflow-assign-group').fire()
        picker.scene.root.lookupButton(ButtonType.CANCEL).fire()
    }
    assert originals.every { !it.metadata.containsKey('Image group') }
    picker = openImagePicker()
    assert onFx {
        !picker.scene.lookup('#workflow-delete-detections').selected &&
                !picker.scene.lookup('#workflow-delete-annotations').selected
    }
    setCleanup(picker, originals, true, true)
    onFx {
        picker.scene.lookup('#workflow-remember-images').selected = true
        def save = picker.scene.lookup('#workflow-save-images')
        assert save.text == 'Save step'
        save.fire()
    }
    assert onFx { !picker.showing && !Window.windows.any { it instanceof Stage && it.showing && it.title == 'Delete image objects' } }
    assert originals.collect(objectCounts) == [[1,1],[1,1]]

    Platform.runLater { window.scene.lookup('#workflow-save').fire() }
    def saveCleanup = nativeWindow('Save workflow')
    onFx {
        def form = saveCleanup.scene.root
        form.applyCss()
        form.lookup('.text-field').text = 'image-cleanup-checkboxes'
        form.lookupButton(form.buttonTypes.find{it.text=="Save"}).fire()
    }
    def cleanupFile = projectFolder.resolve('ci-workflows/image-cleanup-checkboxes.json')
    waitFor('cleanup settings saved') { Files.isRegularFile(cleanupFile) }
    def cleanupInput = json.fromJson(Files.readString(cleanupFile), Map).steps.find { it.id == 'images' }
    assert cleanupInput.settings.deleteDetections && cleanupInput.settings.deleteAnnotations
    assert cleanupInput.settings.projectImages*.id == originals*.ID
    assert cleanupInput.settings.projectImages*.name == originals*.imageName
    onFx {
        window.scene.root.lookupAll('.button').find { it.text == 'New' }.fire()
        def recent = window.scene.lookup('#workflow-recent')
        recent.show()
        def saved = recent.items.find { it.text == 'image-cleanup-checkboxes.json' }
        recent.hide()
        saved.fire()
    }
    picker = openImagePicker()
    assert onFx {
        picker.scene.lookup('#workflow-remember-images').selected &&
                picker.scene.lookup('#workflow-image-picker').targetItems*.ID == originals*.ID &&
                picker.scene.lookup('#workflow-delete-detections').selected &&
                picker.scene.lookup('#workflow-delete-annotations').selected
    }
    onFx {
        picker.scene.root.lookupButton(ButtonType.CANCEL).fire()
        window.scene.root.lookupAll('.button').find { it.text == 'New' }.fire()
    }

    picker = openImagePicker()
    onFx {
        picker.scene.root.applyCss()
        picker.scene.root.layout()
        assert picker.scene.root.lookupAll('.list-view').size() >= 2
        picker.scene.lookup('#workflow-image-picker').targetItems.setAll(originals)
        def right = picker.scene.lookup('#target-list-view')
        ['Control', 'Condition A'].eachWithIndex { group, index ->
            right.selectionModel.clearAndSelect(index)
            picker.scene.lookup('#workflow-group-name').editor.text = group
            picker.scene.lookup('#workflow-assign-group').fire()
        }
        picker.scene.lookup('#workflow-save-images').fire()
    }
    assert originals.collect { it.metadata['Image group'] } == ['Control', 'Condition A']
    def help = onFx { window.scene.root.lookupAll('.button').find { it.text == 'AI Help' } }
    assert help?.graphic != null
    onFx { help.fire() }
    def ai = nativeWindow('CI Workflow · AI Help')
    assert onFx { ai.scene.root.lookupAll('.button').any { it.text == 'Copy prompt' && it.graphic != null } }
    onFx { ai.hide() }
    println 'WORKFLOW_PICKER_AND_AI_HELP_OK'
    def snapshot = { json.fromJson(URI.create(baseUrl + 'state').toURL().text, Map) }
    def initial = snapshot()
    onFx {
        assert graph.engine.executeScript("document.querySelector('#check').click(); !document.querySelector('#checks').hidden")
        assert graph.engine.executeScript("document.querySelectorAll('.check-row').length")>=2
        assert graph.engine.executeScript("document.querySelector('.check-row').click();document.querySelector('.node.located')!==null")
        assert window.scene.lookup('#workflow-run').disabled
        println 'WORKFLOW_CHECK_PANEL_OK'
    }
    assert initial.workflow.steps.find { it.kind == 'SEGMENTATION' }.outputs.toSet() == ['OBJECTS','MEASUREMENTS'].toSet()
    assert initial.workflow.steps.find { it.kind == 'ANALYSIS' }.issues.any { it.message.contains('measurements') }
    assert initial.workflow.steps.find { it.id == 'denoise' }.keepOutputInProject == false
    sendCommand(['keep-output','denoise',true])
    waitFor('Denoise output retention changed') {
        def denoise = snapshot().workflow.steps.find { it.id == 'denoise' }
        denoise.keepOutputInProject == true && denoise.configured
    }
    sendCommand(['configure','denoise'])
    def retentionDenoise = nativeWindow('CI Denoise')
    onFx {
        def pane = retentionDenoise.scene.root
        pane.applyCss()
        pane.lookupAll('.button').find { it instanceof Button && it.text == 'Save step' }.fire()
    }
    waitFor('Output retention survived the Denoise settings dialog') {
        def denoise = snapshot().workflow.steps.find { it.id == 'denoise' }
        denoise.keepOutputInProject == true && denoise.configured
    }
    def connectSockets = { String source, String target, String port ->
        sendCommand(['wire',source,target,port])
        waitFor("${source} to ${target} on ${port}") {
            snapshot().workflow.links.any { it.source == source && it.target == target && it.port == port }
        }
    }
    sendCommand(['add','CALIBRATION',240,330])
    sendCommand(['add','SAVE_RESULTS',840,330])
    def added = waitFor('calibration and Save Results added to the canvas') {
        def steps = snapshot().workflow.steps
        steps.size() == 6 ? steps : null
    }
    def calibrationStep = added.find { it.kind == 'CALIBRATION' }.id
    def saveStep = added.find { it.kind == 'SAVE_RESULTS' }.id
    connectSockets('denoise', calibrationStep, 'IMAGES')
    sendCommand(['wire',calibrationStep,'denoise','IMAGES'])
    waitFor('cycle rejected in the canvas') { onFx {
        window.scene.lookup('#workflow-status').text.contains('cycle')
    } }
    sendCommand(['wire','images','analysis','OBJECTS'])
    waitFor('mismatched ports rejected in the canvas') { onFx {
        window.scene.lookup('#workflow-status').text.contains('same data type')
    } }
    assert !snapshot().workflow.links.any { it.source == 'images' && it.target == 'analysis' }
    sendCommand(['unwire','segment','analysis','MEASUREMENTS'])
    waitFor('Measurements link removed') {
        !snapshot().workflow.links.any { it.source == 'segment' && it.target == 'analysis' }
    }
    connectSockets('segment', 'analysis', 'OBJECTS')
    assert !snapshot().workflow.steps.find { it.id == 'analysis' }.issues.any { it.level=='error' }
    connectSockets('segment', 'analysis', 'MEASUREMENTS')
    connectSockets('analysis', saveStep, 'RESULTS')
    waitFor('bundled data route') { onFx {
        graph.engine.executeScript("""
            document.querySelectorAll('[data-node=segment] .output[data-type=DATA]').length===1 &&
            document.querySelectorAll('[data-node=analysis] .input[data-type=DATA]').length===1 &&
            document.querySelectorAll('[data-node=analysis] .input[data-type=RESULTS]').length===1 &&
            document.querySelectorAll('.wire-badge[data-source=segment][data-target=analysis]').length===1
        """)
    } }
    sendCommand(['unwire','segment','analysis','DATA'])
    waitFor('disconnect all underlying channels') {
        !snapshot().workflow.links.any {it.source=='segment' && it.target=='analysis'}
    }
    sendCommand(['undo'])
    waitFor('restore typed links in one edit') {
        snapshot().workflow.links.count {it.source=='segment' && it.target=='analysis'}==2
    }
    println 'WORKFLOW_DATA_PORTS_OK'
    Platform.runLater { window.scene.root.lookupAll('.button').find { it.text == 'New' }.fire() }
    def discardGraph = nativeWindow('Unsaved workflow')
    onFx {
        def pane = discardGraph.scene.root
        pane.lookupButton(pane.buttonTypes.find { it.text == 'Discard' }).fire()
    }
    waitFor('initial workflow restored') { snapshot().workflow.steps.size() == 4 }
    println 'WORKFLOW_CANVAS_CONNECTIONS_OK'
    onFx {
        var scene = window.scene
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(scene.snapshot(null), null),
                'PNG', root.resolve('Workflow.png').toFile())
    }
    def data = originals[0].readImageData()
    def ch = [index:0,name:data.server.getChannel(0).name]
    data.server.close()
    def interpreter = System.getenv('QUPATH_FULL_PYTHON')
    def config = [version:1, steps:[
        [id:'images', kind:'INPUT', x:20, y:90, settings:[:]],
        [id:'denoise', kind:'DENOISE', x:225, y:90, settings:[keepOutputInProject:true, format:'OME_TIFF', maxZ:false, tileSize:128, overlap:32,
             channels:[], device:'CPU', python:'', model:'NOISE2NOISE_FMD', strength:0, weights:'', context:'']],
        [id:'segment', kind:'SEGMENTATION', x:430, y:90, settings:[engine:'CELLPOSE', python:interpreter, model:'cyto3',
             device:'cpu', channels:[primary:ch], downsample:2, diameter:0, threshold:0, flowThreshold:0.4, minDistance:1,
             spotRadius:2, expansion:0, mean:0, gaussian:0, annotations:false, excludeBorder:false, measurements:true,
             replaceSpots:false, cells:false, pixelSize:0]],
        [id:'analysis',kind:'ANALYSIS',x:635,y:90,settings:[annotations:false,detections:true,python:'',script:'''import csv,json,sys
from pathlib import Path
p=Path(sys.argv[1])
request=json.loads(p.read_text(encoding="utf-8"))
assert request["aggregate"]
assert request["image_count"]==2
source=request["sources"]["detections"]
with (p.parent/source["path"]).open(encoding="utf-8") as f:
    rows=list(csv.DictReader(f))
assert len({row["Project Entry ID"] for row in rows})==2
assert {row["Image group"] for row in rows} == {"Control", "Condition A"}
assert {row["CI Workflow step"] for row in rows} == {"segment", "segment-2"}
assert len({row["Object ID"] for row in rows}) == len(rows)
print("AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS", len(rows))
from PIL import Image
output=p.parent/"output"
with (output/"measurement.tsv").open("w",encoding="utf-8",newline="") as f:
    writer=csv.writer(f, delimiter="\t")
    writer.writerow(["Metric","Value","Background","Count","Group","Check","Final column"])
    writer.writerow(["Rows",len(rows),2,3,"A,\tB",True,"RIGHTMOST_CELL"])
    for i in range(125):
        writer.writerow(["Region "+str(i+1),i,2,3,"A",True,"FINAL_ROW" if i==124 else "Sample"])
Image.new("RGB",(24,18),(15,110,92)).save(output/"plot.png")
Image.new("RGB",(18,24),(48,92,70)).save(output/"overlay.png")
(output/"plot.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg" width="24" height="18"><rect width="24" height="18" fill="green"/></svg>',encoding="utf-8")
(output/"vector.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg" width="240" height="140" viewBox="0 0 240 140"><rect x="10" y="10" width="220" height="120" fill="#177a66"/><circle cx="120" cy="70" r="36" fill="#f9db73"/></svg>',encoding="utf-8")
(output/"results.json").write_text(json.dumps({"version":1,"items":[
    {"kind":"table","path":"measurement.tsv","title":"Measurement table"},
    {"kind":"plot","path":"plot.png","title":"Analysis plot"},
    {"kind":"plot","path":"vector.svg","title":"SVG-only plot"},
    {"kind":"image","path":"overlay.png","title":"Analysis image"}]}),encoding="utf-8")
''']]],links:[[source:'images',target:'denoise'],[source:'denoise',target:'segment'],[source:'segment',target:'analysis',port:'MEASUREMENTS']]]
    def secondSeg = json.fromJson(json.toJson(config.steps[2]), Map)
    secondSeg.id = 'segment-2'
    secondSeg.y = 280
    config.steps.add(3, secondSeg)
    config.links.add([source:'denoise',target:'segment-2',port:'IMAGES'])
    config.links.add([source:'segment-2',target:'analysis',port:'MEASUREMENTS'])
    config.steps.add([id:'save-results',kind:'SAVE_RESULTS',x:900,y:90,settings:[pdf:true]])
    def outputView = [preview:true,width:270,extra:38]
    config.editor = [boxes:['save-results':outputView],routes:[:],groups:[]]
    config.links.add([source:'analysis',target:'save-results',port:'RESULTS'])
    Files.createDirectories(projectFolder.resolve('ci-workflows'))
    Files.writeString(projectFolder.resolve('ci-workflows/integration.json'), json.toJson(config))
    def session = root.resolve('mcp/session.json')
    waitFor('shared MCP descriptor') { Files.isRegularFile(session) }
    client = new ProcessBuilder(interpreter, '-u', root.resolve('mcp/ci-analysis-mcp.py').toString(), '--session', session.toString()).start()
    def input = client.outputStream.newWriter('UTF-8')
    def output = client.inputStream.newReader('UTF-8')
    int sequence = 0
    def rpc = { String method, Map args ->
        input.write(json.toJson([jsonrpc:'2.0',id:++sequence,method:method,params:args])+'\n'); input.flush()
        def reply = json.fromJson(output.readLine(), Map)
        assert !reply.error : reply
        reply.result
    }
    assert rpc('initialize',[protocolVersion:'2025-11-25']).serverInfo.name == 'qupath-ci'
    assert rpc('tools/list',[:]).tools*.name.contains('workflow_run')
    def tool = { String name, Map args ->
        def result = rpc('tools/call',[name:name,arguments:args])
        assert !result.isError : result
        json.fromJson(result.content[0].text, Object)
    }
    def selectRunImages = { List entries ->
        def imagePicker = openImagePicker()
        onFx {
            imagePicker.scene.lookup('#workflow-image-picker').targetItems.setAll(entries)
            imagePicker.scene.lookup('#workflow-save-images').fire()
        }
        waitFor("selected workflow images") { tool('workflow_context',[:]).selected_image_ids == entries*.ID }
    }
    def runWorkflow = { String name, List entries ->
        if (entries.size() == 1) {
            if (tool('workflow_context',[:]).selected_image_ids.size() > 1)
                selectRunImages(entries)
            return tool('workflow_run',[name:name,image_ids:entries*.ID])
        }
        Platform.runLater { window.scene.root.lookupAll('.button').find { it.text == 'Open…' }.fire() }
        def openWorkflow = nativeWindow('Open workflow')
        onFx {
            def pane = openWorkflow.scene.root
            pane.applyCss()
            pane.lookup('.combo-box').value = name.endsWith('.json') ? name : name + '.json'
            pane.lookupButton(pane.buttonTypes.find{it.text=="Open"}).fire()
        }
        selectRunImages(entries)
        onFx { window.scene.lookup('#workflow-run').fire() }
        waitFor("started manual workflow ${name}") {
            def report = tool('workflow_status',[:])
            report.state != 'Idle' ? report : null
        }
    }
    def installedSkills=tool('ci_list_skills',[:])*.name.toSet()
    println 'CI_SKILLS '+installedSkills
    assert installedSkills.containsAll(['qupath-ci-trackastra','qupath-ci-groovy','qupath-ci-workflow','qupath-ci-confluence'])
    assert tool('ci_read_skill',[name:'qupath-ci-object-classifier']).content.contains('OBJECT_CLASSIFIER')
    assert tool('ci_read_skill',[name:'qupath-ci-groovy']).content.contains('getCurrentImageData()')
    def skills = rpc('resources/list',[:]).resources
    assert skills.size() == installedSkills.size()
    assert skills*.uri.contains('qupath-ci-skill://qupath-ci-groovy/SKILL.md')
    assert rpc('resources/read',[uri:'qupath-ci-skill://qupath-ci-groovy/SKILL.md']).contents[0].text.contains('script.log')
    assert tool('ci_read_skill',[name:'qupath-ci-denoise']).content.contains('FluoResFM')
    assert rpc('resources/read',[uri:'qupath-ci-skill://qupath-ci-workflow/SKILL.md']).contents[0].text.contains('MEASUREMENTS')
    println 'WORKFLOW_SKILLS_OK'
    assert tool('workflow_context',[:]).images.size() == 2
    def groovyKind = tool('workflow_context',[:]).step_kinds.find { it.kind == 'GROOVY' }
    assert groovyKind.label == 'QuPath Script' && groovyKind.inputs == ['IMAGES','OBJECTS','MEASUREMENTS']
    assert groovyKind.outputs == groovyKind.inputs
    assert tool('workflow_read',[name:'integration']).steps.size() == 6
    assert tool('workflow_context',[:]).selected_image_ids == originals*.ID
    def runSpec = rpc('tools/list',[:]).tools.find { it.name == 'workflow_run' }
    assert runSpec.get('inputSchema').get('properties')?.get('image_ids')?.get('maxItems') == 1 : json.toJson(runSpec)
    for (def requested : [originals*.ID, [originals[0].ID]]) {
        def blocked = rpc('tools/call',[name:'workflow_run',arguments:[name:'integration',image_ids:requested]])
        assert blocked.isError && blocked.content[0].text.contains('Run workflow')
    }
    assert originals.collect(objectCounts) == [[1,1],[1,1]]
    println 'WORKFLOW_MCP_SINGLE_IMAGE_OK'

    def cleanupGraph = { boolean detections, boolean annotations ->
        [version:1, steps:[
            [id:'images',kind:'INPUT',x:20,y:90,settings:[deleteDetections:detections,deleteAnnotations:annotations]],
            [id:'finish',kind:'DENOISE',x:280,y:90,settings:[:],bypass:true]],
          links:[[source:'images',target:'finish',port:'IMAGES']]]
    }
    def cleanupRun = { String name, boolean detections, boolean annotations, List entries ->
        assert tool('workflow_save',[name:name,workflow:cleanupGraph(detections,annotations)]).saved
        runWorkflow(name, entries)
        waitFor(name) {
            def report = tool('workflow_status',[:])
            report.state != 'Running' ? report : null
        }
    }
    selectRunImages([originals[0]])
    def tooMany = rpc('tools/call',[name:'workflow_run',arguments:[name:'integration',image_ids:originals*.ID]])
    assert tooMany.isError && tooMany.content[0].text.contains('Run workflow')
    // An unselected edited viewer must stay dirty. The next full run must persist its edits.
    onFx {
        gui.imageData.hierarchy.annotationObjects.first().setName('Open image edit')
        gui.imageData.setChanged(true)
    }
    def otherRun = cleanupRun('skip-open-image',false,false,[originals[1]])
    assert otherRun.state == 'Finished' && onFx { gui.imageData.isChanged() }
    assert originals[0].readHierarchy().annotationObjects.first().name != 'Open image edit'
    def savedInput = cleanupRun('autosave-open-image',false,false,[originals[0]])
    assert savedInput.state == 'Finished' && !onFx { gui.imageData.isChanged() }
    assert savedInput.metrics.images.autosavedImages == 1
    assert originals[0].readHierarchy().annotationObjects.first().name == 'Open image edit'
    assert originals.collect(objectCounts) == [[1,1],[1,1]]
    def savedAgain = cleanupRun('unchanged-open-image',false,false,[originals[0]])
    assert savedAgain.state == 'Finished' && !savedAgain.metrics.images.containsKey('autosavedImages')
    println "WORKFLOW_AUTOSAVE_OK"

    def cleaned = cleanupRun('cleanup-detections',true,false,[originals[0]])
    assert cleaned.state == 'Finished' && cleaned.steps.finish.state == 'Bypassed'
    assert cleaned.steps.images.message == 'Deleted 1 detection and 0 annotations from 1 image.'
    assert originals.collect(objectCounts) == [[0,1],[1,1]]
    assert onFx { gui.imageData.hierarchy.detectionObjects.isEmpty() && !gui.imageData.isChanged() }
    cleaned = cleanupRun('cleanup-annotations',false,true,[originals[1]])
    assert cleaned.state == 'Finished'
    assert cleaned.steps.images.message == 'Deleted 0 detections and 1 annotation from 1 image.'
    assert originals.collect(objectCounts) == [[0,1],[1,0]]
    def remaining = originals[1].readImageData()
    try { assert remaining.hierarchy.detectionObjects.first().parent.is(remaining.hierarchy.rootObject) }
    finally { remaining.server.close() }
    cleaned = cleanupRun('cleanup-both',true,true,originals)
    assert cleaned.state == 'Finished' && cleaned.steps.finish.state == 'Bypassed'
    assert cleaned.steps.images.message == 'Deleted 1 detection and 1 annotation from 2 images.'
    assert originals.collect(objectCounts) == [[0,0],[0,0]]
    assert onFx { gui.imageData.hierarchy.annotationObjects.isEmpty() }
    println 'WORKFLOW_IMAGE_CLEANUP_OK'

    assert runWorkflow('integration',originals).state == 'Running'
    def finish = waitFor('workflow output') { def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null }
    println json.toJson(finish)
    assert finish.state == 'Finished' : finish
    assert finish.steps.every { id, state -> state.state == 'Done' && state.fraction == 1 }
    assert project.imageList.size() == 4
    def archive = Path.of(finish.output).resolve('analysis/analysis.zip')
    new java.util.zip.ZipFile(archive.toFile()).withCloseable { zip ->
        assert new String(zip.getInputStream(zip.getEntry('text.txt')).readAllBytes()).contains('AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS')
        assert zip.getEntry('input/detections.csv')
    }
    assert finish.metrics.segment.detections>0
    assert finish.metrics.segment.annotations>0
    assert finish.metrics.segment.measurementColumns>0
    waitFor('measurement indicators') { onFx {
        graph.engine.executeScript("document.querySelectorAll('[data-node=segment] .output .data-marks i').length===3")
    } }
    onFx { graph.engine.executeScript("""
      (() => {
        const port=document.querySelector('[data-node=segment] .port.output');
        port.dispatchEvent(new PointerEvent('pointerenter',{clientX:480,clientY:120}));
        return true;
      })()
    """) }
    def tooltipText=onFx{graph.engine.executeScript("document.querySelector('#connection-tooltip').innerText")}
    assert tooltipText.contains('detections') && tooltipText.contains('measurement columns') : tooltipText
    println 'WORKFLOW_DATA_TOOLTIP_OK'
    println 'WORKFLOW_BATCH_AND_MCP_OK'
    def runFolder = Path.of(finish.output)
    assert runFolder.parent == projectFolder.resolve('ci-workflows/integration/runs')
    assert runFolder.fileName.toString() ==~ /\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}-\d{3}(-\d+)?/
    def savedFolder = runFolder.resolve('save-results/results')
    def resultsReport = json.fromJson(Files.readString(savedFolder.resolve('results.json')), Map)
    assert resultsReport.analyses*.step == ['analysis']
    def savedAnalysis = resultsReport.analyses[0]
    assert Files.readString(savedFolder.resolve(savedAnalysis.text)).startsWith('AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS')
    assert savedAnalysis.items*.kind == ['table','plot','plot','image']
    assert savedAnalysis.items.every { Files.size(savedFolder.resolve(it.path)) > 0 }
    def savedTable = savedFolder.resolve(savedAnalysis.items[0].path)
    assert savedTable.fileName.toString().endsWith('.csv')
    def tableLines = Files.readAllLines(savedTable)
    assert tableLines.size() == 127 && tableLines[0] == 'Metric,Value,Background,Count,Group,Check,Final column'
    assert tableLines[1].contains('"A,\tB"') && tableLines.last().endsWith(',FINAL_ROW')
    assert Files.isRegularFile(savedFolder.resolve(savedAnalysis.items[1].svg))
    assert Files.isRegularFile(savedFolder.resolve(savedAnalysis.items[2].svg))
    def pdf = savedFolder.resolve('report.pdf')
    assert Files.size(pdf) > 5000
    Files.newInputStream(pdf).withCloseable { stream ->
        assert new String(stream.readNBytes(5), java.nio.charset.StandardCharsets.US_ASCII) == '%PDF-'
    }
    println 'SAVE_RESULTS_PDF=' + pdf
    assert Files.isRegularFile(runFolder.resolve('save-results/workflow-run.json'))
    assert finish.results == ['analysis']
    def expectOutputPreview = { String id ->
        waitFor("eye and decoded preview on " + id) {
            onFx { graph.engine.executeScript('''(() => {
                const card = document.querySelector('[data-node="STEP"]');
                const eye = card?.querySelector('.eye');
                const img = card?.querySelector('.preview img');
                return eye?.getAttribute('aria-pressed')==='true' && img?.naturalWidth > 0;
            })()'''.replace('STEP',id)) }
        }
    }
    expectOutputPreview('save-results')
    def page = snapshot().previews['save-results']
    println 'SAVE_PREVIEW_FIRST '+page
    assert page.plot && page.count == 2 && page.name == 'Analysis plot'
    sendCommand(['preview','save-results',1])
    waitFor('second saved PNG') { def p=snapshot().previews['save-results']; p?.name=='Analysis image' && p.url }
    println 'SAVE_PREVIEW_SECOND '+snapshot().previews['save-results']
    sendCommand(['box','save-results',false,270,38])
    waitFor('hidden saved preview') { !snapshot().previews['save-results'] }
    sendCommand(['box','save-results',true,270,38])
    expectOutputPreview('save-results')
    println 'WORKFLOW_SAVED_PLOTS_OK'
    sendCommand(['results','analysis'])
    def results = nativeWindow('Script Results')
    def outputTabs = waitFor('archived tabs and exports') {
        onFx {
            def pane = results.scene.root
            pane.applyCss()
            pane.layout()
            def tabs = pane.lookup('#analysis-output-tabs')
            tabs != null && pane.lookup('#analysis-log').text.contains('AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS')
                && !pane.lookup('#analysis-save-run').disabled ? tabs : null
        }
    }
    onFx {
        assert results.owner == window
        assert outputTabs.tabs*.text == ['Text','Tables','Plots','Images']
    }
    for (def section : ['Tables':'tables','Plots':'plots','Images':'images']) {
        onFx { outputTabs.selectionModel.select(outputTabs.tabs.find { it.text == section.key }) }
        waitFor('exportable ' + section.key) { onFx {
            def pane = results.scene.root
            pane.applyCss()
            pane.layout()
            def list = pane.lookup('#analysis-' + section.value + '-items')
            list != null && list.items.size() == (section.key == 'Plots' ? 2 : 1)
        } }
    }
    // Verify that workspace close reaches both a modeless settings window and its result child.
    sendCommand(['configure','analysis'])
    def settingsWindow = nativeWindow('CI Analysis · Workflow settings')
    assert onFx { settingsWindow.owner == window && settingsWindow.modality == javafx.stage.Modality.NONE }
    onFx {
        window.setWidth(1040)
        window.setHeight(620)
    }
    waitFor('workflow resize') { onFx { Math.abs(window.width - 1040) < 2 && Math.abs(window.height - 620) < 2 } }
    onFx { window.close() }
    waitFor('step dialogs close with Workflow') { onFx { !settingsWindow.showing && !results.showing && !window.showing } }
    onFx {
        def width = PathPrefs.createPersistentPreference('ciWorkflow.windowWidth', -1.0)
        def height = PathPrefs.createPersistentPreference('ciWorkflow.windowHeight', -1.0)
        assert Math.abs(width.get() - 1040) < 2 && Math.abs(height.get() - 620) < 2
        def loader = gui.getMenu('Extensions>CI Workflow', false).items.first().onAction.class.classLoader
        def size = Class.forName('qupath.ext.ciworkflow.WorkflowWindowSize', true, loader)
        def remember = size.getDeclaredMethod('remember', Stage.class, Window.class)
        assert remember.trySetAccessible()
        var fresh = new Stage()
        fresh.setMinWidth(720)
        fresh.setMinHeight(520)
        remember.invoke(null, fresh, gui.stage)
        assert Math.abs(fresh.width - 1040) < 2 && Math.abs(fresh.height - 620) < 2
        gui.getMenu('Extensions>CI Workflow', false).items.first().fire()
    }
    def priorGraph=graph
    graph=onFx{window.scene.lookup('#workflow-graph')}
    assert graph!=priorGraph
    baseUrl = waitFor('reopened workflow graph') { onFx {
        def url = graph.engine.location
        url?.startsWith('http://127.0.0.1:') && !graph.disabled && graph.opacity==1 ? url : null
    } }
    waitFor('reopened workflow publishes the previous result') { snapshot().run?.results == ['analysis'] }
    expectOutputPreview('save-results')
    println 'WORKFLOW_RESULTS_AND_WINDOWS_OK'
    def silent = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'analysis',kind:'ANALYSIS',x:260,y:90,settings:[annotations:false,detections:true,python:'',script:'pass']],
        [id:'save',kind:'SAVE_RESULTS',x:520,y:90,settings:[:]]],
        links:[[source:'images',target:'analysis',port:'IMAGES'],[source:'analysis',target:'save',port:'RESULTS']]]
    assert tool('workflow_save',[name:'silent-analysis',workflow:silent]).saved
    runWorkflow('silent-analysis',[project.imageList[2]])
    def silentResult = waitFor('silent analysis') {
        def report = tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert silentResult.state == 'Finished' && silentResult.results.isEmpty()
    assert silentResult.steps.save.state == 'Skipped'
    assert !Files.exists(Path.of(silentResult.output).resolve('save'))
    println 'WORKFLOW_EMPTY_RESULTS_OK'

    def twoScripts = [version:1,steps:[
        silent.steps[0], silent.steps[1] + [settings:silent.steps[1].settings + [script:'print("START-"+"x"*110000+"-END")']],
        silent.steps[1] + [id:'independent', y:270, settings:silent.steps[1].settings + [script:'print("SECOND_ANALYSIS_OUTPUT")']],
        silent.steps[2]],
        editor:[boxes:[save:outputView],routes:[:],groups:[]],
        links:silent.links + [[source:'images',target:'independent',port:'IMAGES'], [source:'independent',target:'save',port:'RESULTS']]]
    assert tool('workflow_save',[name:'Two analyses',workflow:twoScripts]).saved
    runWorkflow('Two analyses.json',[project.imageList[2]])
    def twoResult = waitFor('both analysis results') {
        def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert twoResult.state == 'Finished' : twoResult
    def twoFolder = Path.of(twoResult.output).resolve('save/results')
    assert twoFolder.parent.parent.parent.parent.fileName.toString() == 'Two analyses'
    def completeText = Files.readString(twoFolder.resolve('analysis/text.txt'))
    assert completeText.startsWith('START-') && completeText.stripTrailing().endsWith('-END') && completeText.size() > 110000
    assert Files.readString(twoFolder.resolve('independent/text.txt')).strip() == 'SECOND_ANALYSIS_OUTPUT'
    assert !Files.exists(twoFolder.resolve('report.pdf'))
    waitFor('text-only results summary') { snapshot().previews.save?.notice == 'Saved 2 logs' }
    println 'WORKFLOW_SAVE_RESULTS_OK'
    assert finish.steps.segment.state == 'Done'
    def badSettings = json.fromJson(json.toJson(config), Map)
    badSettings.steps.find { it.id == 'segment' }.settings.measurements = false
    assert tool('workflow_save',[name:'missing-measurements',workflow:badSettings]).saved
    assert tool('workflow_validate',[name:'missing-measurements']).analysis.any { it.level=='error' }
    def invalid = rpc('tools/call',[name:'workflow_run',arguments:[name:'missing-measurements',image_ids:[originals[0].ID]]])
    assert invalid.isError && invalid.content[0].text.contains('measurements')
    def missingModel = json.fromJson(json.toJson(config), Map)
    missingModel.steps.find { it.id == 'segment' }.settings.model = root.resolve('missing-checkpoint').toString()
    assert tool('workflow_save',[name:'missing-local-segmentation-model',workflow:missingModel]).saved
    assert tool('workflow_validate',[name:'missing-local-segmentation-model']).segment.any { it.message.contains('Missing Cellpose') }
    def refusedModel = rpc('tools/call',[name:'workflow_run',
            arguments:[name:'missing-local-segmentation-model',image_ids:[originals[0].ID]]])
    assert refusedModel.isError && refusedModel.content[0].text.contains('Missing Cellpose')
    assert project.imageList.size() == 4
    badSettings.links.find { it.source == 'segment' && it.target == 'analysis' }.port = 'OBJECTS'
    assert tool('workflow_save',[name:'object-only-segmentation',workflow:badSettings]).saved
    assert tool('workflow_validate',[name:'object-only-segmentation']).values().every { it.isEmpty() }
    def bypass = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'bypass',kind:'DENOISE',x:282,y:90,settings:[:],bypass:true]],
        links:[[source:'images',target:'bypass',port:'IMAGES']]]
    assert tool('workflow_save',[name:'bypass',workflow:bypass]).saved
    runWorkflow('bypass',originals)
    def bypassed = waitFor('bypassed step') {
        def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert bypassed.state == 'Finished' && bypassed.steps.bypass.state == 'Bypassed'
    assert project.imageList.size() == 4
    def reversed = [version:1, steps:config.steps.findAll { it.id in ['images','segment','denoise'] },
        links:[[source:'images',target:'segment',port:'IMAGES'],[source:'segment',target:'denoise',port:'IMAGES']]]
    def graphClass = window.scene.root.lookup("#workflow-graph").class.classLoader
    def modelClass = Class.forName('qupath.ext.ciworkflow.Workflow', true,
        gui.getMenu('Extensions>CI Workflow', false).items.first().onAction.class.classLoader)
    def graphDefinition = json.fromJson(json.toJson(reversed), modelClass)
    def issues = modelClass.getDeclaredMethod('issues')
    assert issues.trySetAccessible()
    def validation = json.fromJson(json.toJson(issues.invoke(graphDefinition)), Map)
    assert validation.denoise.any { it.level == 'warning' }
    assert validation.denoise.any { it.level == 'error' }
    println 'WORKFLOW_TYPED_PORTS_OK'
    def failing = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'bad-calibration',kind:'CALIBRATION',x:260,y:90,settings:[x:-1,y:0.4]],
        [id:'never',kind:'DENOISE',x:510,y:90,settings:[:]]],
        links:[[source:'images',target:'bad-calibration'],[source:'bad-calibration',target:'never']]]
    assert tool('workflow_save',[name:'failure',workflow:failing]).saved
    runWorkflow('failure',originals)
    def failed = waitFor('stop on error') {
       def report = tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert failed.state == 'Failed' && failed.step == 'bad-calibration'
    assert failed.message.contains('positive finite')
    assert failed.steps.never.state == 'Not run'
    assert Files.isRegularFile(Path.of(failed.output).resolve('error.txt'))
    waitFor('visible workflow failure text') { onFx {
        window.scene.lookup('#workflow-status').text.contains('positive finite')
    } }
    println 'WORKFLOW_STOP_ON_ERROR_OK'
    def fixture = ImageServers.buildServer(root.resolve('two-channels.ome.tif').toUri())
    def fixtureEntry
    try {
        assert fixture.nChannels() == 2
        fixtureEntry = project.addImage(fixture.getBuilder())
        fixtureEntry.setImageName('Synthetic two-channel image')
        def classifier = qupath.opencv.ml.pixel.PixelClassifiers.createThresholdClassifier(fixture.pixelCalibration, 0, 1000,
            qupath.lib.objects.classes.PathClass.fromString('Background'), qupath.lib.objects.classes.PathClass.fromString('Signal'))
        project.pixelClassifiers.put('Workflow threshold', classifier)
    } finally { fixture.close() }
    project.syncChanges()
    def pipeline = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'calibrate',kind:'CALIBRATION',x:240,y:250,settings:[x:0.42,y:0.45,z:1.1,frameSeconds:2]],
        [id:'unmix',kind:'UNMIX',x:225,y:90,settings:[keepOutputInProject:true,method:'MANUAL',channels:[0,1],forwardAlpha:0.12,
                reverseAlpha:0,alphaLimit:0,iterations:0,clipNegative:true]],
        [id:'deconv',kind:'DECONVOLVE',x:430,y:90,settings:[keepOutputInProject:true,outputFormat:'ome-tiff',iterations:2,device:'cpu']],
        [id:'pixel',kind:'PIXELS',x:635,y:90,settings:[classifier:'Workflow threshold',detections:false,
                minimumArea:0,minimumHole:0,measurements:true]]],
        links:[[source:'images',target:'calibrate'],[source:'calibrate',target:'unmix'],[source:'unmix',target:'deconv'],[source:'deconv',target:'pixel']]]
    assert tool('workflow_save',[name:'other-blocks',workflow:pipeline]).saved == 'other-blocks.json'
    assert runWorkflow('other-blocks',[fixtureEntry]).state == 'Running'
    def tested = waitFor('optional block outputs') {
        def report = tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    println json.toJson(tested)
    assert tested.state == 'Finished' : tested
    def unmixXML = Files.list(Path.of(tested.output).resolve('unmix')).withCloseable { paths ->
        Files.readString(paths.filter { it.toString().endsWith('.ome.zarr') }.findFirst().get().resolve('OME/METADATA.ome.xml'))
    }
    assert unmixXML.contains('EmissionWavelength="509"') && unmixXML.contains('>1.2,0.9</')
    assert tested.steps.every { id, state -> state.state == 'Done' && state.fraction == 1 }
    assert project.imageList.size() == 7
    def savedImage = project.imageList.last().readImageData()
    try {
        def objects = savedImage.hierarchy.annotationObjects
        assert !objects.isEmpty()
        assert objects.every { object ->
            object.measurementList.names.any { it.startsWith('Area ') } &&
                    object.measurementList.names.any { it.endsWith(': Mean') }
        }
    } finally { savedImage.server.close() }
    def calibrated = fixtureEntry.readImageData()
    try {
        def pixel = calibrated.server.pixelCalibration
        assert Math.abs(pixel.pixelWidthMicrons - 0.42) < 1e-6
        assert Math.abs(pixel.pixelHeightMicrons - 0.45) < 1e-6
        assert Math.abs(pixel.getZSpacingMicrons() - 1.1) < 1e-6
    } finally { calibrated.server.close() }
    def tz = ImageServers.buildServer(root.resolve('calibration-tz.ome.tif').toUri())
    def timed
    try {
        assert tz.nTimepoints() == 2 && tz.nZSlices() == 2
        timed = project.addImage(tz.getBuilder())
        timed.setImageName('Calibration T/Z image')
    } finally { tz.close() }
    project.syncChanges()
    def calibrationOnly = [version:1,steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'calibration',kind:'CALIBRATION',x:260,y:90,settings:[x:0.32,y:0.45,z:1.6,frameSeconds:2.5]]],
        links:[[source:'images',target:'calibration']]]
    assert tool('workflow_save',[name:'calibration-tz',workflow:calibrationOnly]).saved
    runWorkflow('calibration-tz',[timed])
    def calibratedTz = waitFor('persisted spatial and temporal calibration') {
        def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert calibratedTz.state == 'Finished' : calibratedTz
    def reloaded = timed.readImageData()
    try {
        def timeCalibration = reloaded.server.pixelCalibration
        assert Math.abs(timeCalibration.getZSpacingMicrons() - 1.6) < 1e-6
        assert timeCalibration.timeUnit == TimeUnit.SECONDS
        assert Math.abs(timeCalibration.getTimepoint(1) - 2.5) < 1e-6
    } finally { reloaded.server.close() }
    println 'WORKFLOW_CALIBRATION_OK'
    println 'WORKFLOW_EXTRA_BLOCKS_OK'

    def examplePixels = fixtureEntry.readImageData()
    try {
        examplePixels.setImageType(qupath.lib.images.ImageData.ImageType.FLUORESCENCE)
        fixtureEntry.saveImageData(examplePixels)
    } finally { examplePixels.server.close() }
    onFx { assert gui.openImageEntry(fixtureEntry) }
    def pixelsToAnalysis = [version:1, steps:[pipeline.steps.find { it.id == 'images' },
        pipeline.steps.find { it.id == 'pixel' },
        [id:'object-analysis',kind:'ANALYSIS',x:900,y:90,settings:[annotations:true,detections:false,python:'',script:'''import csv,json,sys
from pathlib import Path
p = Path(sys.argv[1])
source = json.loads(p.read_text(encoding="utf-8"))["sources"]["annotations"]
with (p.parent / source["path"]).open(encoding=source["encoding"], newline="") as file:
    rows = list(csv.DictReader(file, delimiter=source["delimiter"]))
assert rows and all(row["Object ID"] for row in rows)
print("PIXEL_OBJECTS_OK")
''']]], links:[[source:'images',target:'pixel',port:'IMAGES'],
        [source:'pixel',target:'object-analysis',port:'OBJECTS']]]
    assert tool('workflow_save',[name:'pixel-objects-to-analysis',workflow:pixelsToAnalysis]).saved
    runWorkflow('pixel-objects-to-analysis',[fixtureEntry])
    def pixelObjects = waitFor('pixel objects reach Analysis') {
        def report = tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert pixelObjects.state == 'Finished' : pixelObjects
    new java.util.zip.ZipFile(Path.of(pixelObjects.output).resolve('object-analysis/analysis.zip').toFile()).withCloseable { zip ->
        assert zip.getInputStream(zip.getEntry('text.txt')).getText('UTF-8').contains('PIXEL_OBJECTS_OK')
    }
    assert onFx { !gui.imageData.hierarchy.annotationObjects.isEmpty() && !gui.imageData.isChanged() }
    println 'WORKFLOW_PIXEL_OBJECTS_OK'

    def transformedInputs = ['prep-source.ome.tif','saturated.ome.tif'].collect { file ->
        def server = ImageServers.buildServer(root.resolve(file).toUri())
        try {
            def entry = project.addImage(server.getBuilder())
            entry.setImageName(file)
            entry
        } finally { server.close() }
    }
    def sourceData = transformedInputs[0].readImageData()
    try {
        sourceData.updateServerMetadata(new qupath.lib.images.servers.ImageServerMetadata.Builder(sourceData.server.metadata)
                .timepoints(TimeUnit.SECONDS, 0.0d, 8.5d).build())
        def plane = qupath.lib.regions.ImagePlane.getDefaultPlane()
        def rois = qupath.lib.roi.ROIs
        def objects = qupath.lib.objects.PathObjects
        def roi = rois.createRectangleROI(8, 10, 24, 16, plane)
        def annotation = objects.createAnnotationObject(roi, qupath.lib.objects.classes.PathClass.fromString('Crop target'))
        annotation.setName('Reference rectangle')
        annotation.measurementList.put('Example', 11)
        sourceData.hierarchy.addObject(annotation)
        [0.25d,0.75d].eachWithIndex { value, i ->
            def detection = objects.createDetectionObject(rois.createRectangleROI(11 + i * 8, 12, 3, 3, plane))
            detection.measurementList.put('Classifier signal', value)
            sourceData.hierarchy.addObjectBelowParent(annotation, detection, false)
        }
        transformedInputs[0].saveImageData(sourceData)
    } finally { sourceData.server.close() }
    def nativeTypes = qupath.lib.classifiers.object.ObjectClassifiers
    def typeFilter = qupath.lib.objects.PathObjectFilter.DETECTIONS
    def targetClass = qupath.lib.images.servers.ImageChannel.getInstance('Test positive', 0xFF44AA)
    def threshold = nativeTypes.createChannelClassifier(typeFilter, targetClass, 'Classifier signal', 0.5d)
    def nativeFile = root.resolve('native-object.json')
    nativeTypes.writeClassifier(nativeTypes.createCompositeClassifier([threshold]), nativeFile)
    project.objectClassifiers.put('Native test classifier', nativeTypes.readClassifier(nativeFile))
    def roundTrip = root.resolve('native-exported.json')
    nativeTypes.writeClassifier(project.objectClassifiers.get('Native test classifier'), roundTrip)
    assert nativeTypes.readClassifier(roundTrip).pathClasses*.toString() == ['Test positive']
    project.syncChanges()

    def qc = [calibration:true, channels:['Signal'], saturation:true, maxPercent:5, onFailure:'SKIP']
    def exporter = [images:true, annotations:true, detectionLabels:true, annotationMeasurements:true, detectionMeasurements:true]
    def extraGraph = [version:1,steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'qc',kind:'IMAGE_CHECK',x:250,y:90,settings:qc],
        [id:'prepare',kind:'IMAGE_PREPARATION',x:490,y:10,settings:[keepOutputInProject:true,channels:['Signal'],projection:'MAX',crop:'ANNOTATIONS',
                annotationClass:'Crop target']],
        [id:'classify',kind:'OBJECT_CLASSIFIER',x:490,y:230,settings:[classifier:'Native test classifier',resetExisting:true,
                requireMeasurements:true]],
        [id:'export',kind:'EXPORT',x:730,y:230,settings:exporter],
        [id:'export-prep',kind:'EXPORT',x:730,y:10,settings:[images:true]]],
        links:[[source:'images',target:'qc'],[source:'qc',target:'prepare'],[source:'qc',target:'classify'],
               [source:'classify',target:'export',port:'OBJECTS'],[source:'prepare',target:'export-prep']]]
    def runExtra = { String name, Map definition, List entries ->
        assert tool('workflow_save',[name:name,workflow:definition]).saved
        runWorkflow(name,entries)
        waitFor(name) {
            def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
        }
    }
    extraGraph.editor = [boxes:[export:outputView],routes:[:],groups:[]]
    def extra = runExtra('check-prepare-classify-export',extraGraph,transformedInputs)
    println json.toJson(extra)
    assert extra.state == 'Finished' : extra
    expectOutputPreview('export')
    println 'WORKFLOW_EXPORT_PREVIEW_OK'
    def runPath = Path.of(extra.output)
    def checkReport = json.fromJson(Files.readString(runPath.resolve('qc/image-check.json')), List)
    assert checkReport*.decision == ['PASS','SKIP']
    assert checkReport*.saturatedPercent*.get('Signal') == [0.0d,100.0d]
    def prepareExport = json.fromJson(Files.readString(runPath.resolve('export-prep/summary.json')), Map)
    assert prepareExport.state == 'Finished' && prepareExport.requested == 1
    assert prepareExport.images[0].timeCalibration.timepoints == [0.0d,8.5d]
    assert prepareExport.images[0].timeCalibration.unit == 'SECONDS'
    def exportedXML = Files.readString(runPath.resolve('export-prep').resolve(prepareExport.images[0].files[0]).resolve('OME/METADATA.ome.xml'))
    assert exportedXML.contains('Name="Signal"') && exportedXML.contains('EmissionWavelength="509"')
    assert !exportedXML.contains('EmissionWavelength="461"')
    assert exportedXML.contains('>0.9</') && exportedXML.contains('>1.38</')
    println 'WORKFLOW_OME_OPTICS_OK'
    def preparedProjectImage = project.imageList.find { it.ID == prepareExport.images[0].imageId }.readImageData()
    try {
        assert preparedProjectImage.server.pixelCalibration.getTimepoint(1) == 8.5d
    } finally { preparedProjectImage.server.close() }
    def pixels = ImageServers.buildServer(runPath.resolve('export-prep').resolve(prepareExport.images[0].files[0]).toUri())
    try {
        assert pixels.width == 24 && pixels.height == 16 && pixels.nZSlices() == 1 && pixels.nTimepoints() == 2
        assert pixels.nChannels() == 1 && pixels.getChannel(0).name == 'Signal'
        assert Math.abs(pixels.pixelCalibration.pixelWidthMicrons - .45) < 0.0001
        for (int t=0; t<2; t++) {
            def request = qupath.lib.regions.RegionRequest.createInstance(pixels.path, 1.0d, 0, 0, 2, 2, 0, t)
            assert pixels.readRegion(request).raster.getSample(0,0,0) == [240,480][t]
        }
    } finally { pixels.close() }
    def exportReport = json.fromJson(Files.readString(runPath.resolve('export/summary.json')), Map)
    assert exportReport.images[0].detectionCount == 2
    assert exportReport.images[0].files.collect { Path.of(it).fileName.toString() }.toSet() ==
            ['image.ome.zarr','annotations','detections','annotations-label-index.csv','detections-label-index.csv',
             'annotation-measurements.csv','detection-measurements.csv'].toSet()
    def exportedDir = runPath.resolve('export').resolve(exportReport.images[0].files[0]).parent
    def labelAttrs = json.fromJson(Files.readString(exportedDir.resolve('image.ome.zarr/labels/.zattrs')), Map)
    assert labelAttrs.labels == ['annotations','detections']
    def detAttrs = json.fromJson(Files.readString(exportedDir.resolve('image.ome.zarr/labels/detections/.zattrs')), Map)
    assert detAttrs['image-label'].source.image == '../../'
    assert Files.readAllLines(exportedDir.resolve('detections-label-index.csv')).size() == 3
    def detectionCsv = runPath.resolve('export').resolve(exportReport.images[0].files.find { it.endsWith('detection-measurements.csv') })
    assert Files.readString(detectionCsv).contains('Classifier signal')
    assert Files.readString(detectionCsv).contains('Test positive')
    def runSummary = json.fromJson(Files.readString(runPath.resolve('export/workflow-run.json')), Map)
    assert runSummary.state == 'Finished' && runSummary.stepTypes.classify == 'CI Object Classifier'
    def outputData = transformedInputs[0].readImageData()
    try {
        assert outputData.server.nZSlices() == 2 && outputData.server.nChannels() == 2
        assert outputData.hierarchy.detectionObjects.count { it.pathClass?.toString() == 'Test positive' } == 1
    } finally { outputData.server.close() }
    println 'WORKFLOW_OBJECT_CLASSIFIER_OK'

    def checkGraph = [version:1,steps:[extraGraph.steps[0],extraGraph.steps[1],extraGraph.steps[4]],
            links:[[source:'images',target:'qc'],[source:'qc',target:'export']]]
    // Two entries reach Images, but only the quality-approved entry reaches Objects.
    // The disabled filter must never leak the rejected entry onto that branch.
    def splitGraph=[version:1, steps:[extraGraph.steps[0],extraGraph.steps[1],
        [id:'passing',kind:'GROOVY',x:480,y:30,settings:[script:'println getCurrentImageName()']],
        [id:'filter',kind:'FILTER_OBJECTS',x:730,y:30,bypass:true,settings:[:]],
        [id:'probe',kind:'GROOVY',x:980,y:30,settings:[script:'println "ROUTE_TEST"']]],
        links:[[source:'images',target:'qc'],[source:'qc',target:'passing'],
               [source:'images',target:'filter'],[source:'passing',target:'filter',port:'OBJECTS'],
               [source:'filter',target:'probe',port:'OBJECTS']]]
    def routed=runExtra('bypass-mixed-inputs',splitGraph,transformedInputs)
    assert routed.state=='Finished' : routed
    assert Files.readString(Path.of(routed.output).resolve('probe/script.log')).count('ROUTE_TEST')==1
    println 'WORKFLOW_TYPED_BYPASS_OK'
    def skipped = runExtra('qc-skip-all',checkGraph,[transformedInputs[1]])
    assert skipped.state == 'Finished' && skipped.steps['export'].state == 'Skipped'
    checkGraph.steps[1] = checkGraph.steps[1] + [settings:qc + [onFailure:'STOP']]
    def stopped = runExtra('qc-stop',checkGraph,[transformedInputs[1]])
    assert stopped.state == 'Failed' && stopped.steps['export'].state == 'Not run'
    assert stopped.message.contains('100.00% saturated')
    checkGraph.steps[1] = checkGraph.steps[1] + [settings:qc + [onFailure:'CONTINUE',channels:['Missing channel']]]
    checkGraph.steps[2] = checkGraph.steps[2] + [settings:[annotations:true]]
    def continued = runExtra('qc-continue',checkGraph,[transformedInputs[0]])
    assert continued.state == 'Finished' && continued.steps['export'].state == 'Done'
    assert Files.readString(Path.of(continued.output).resolve('qc/image-check.json')).contains('Missing channel')
    println 'WORKFLOW_CHECK_PREP_EXPORT_OK'
    def temporaryInput = [id:'images',kind:'INPUT',x:20,y:90,settings:[:]]
    def temporaryPrep = [id:'prep',kind:'IMAGE_PREPARATION',x:250,y:90,
                         settings:[channels:['Signal'],projection:'NONE',crop:'NONE']]
    def keptDenoise = [id:'denoise',kind:'DENOISE',x:500,y:90,
                       settings:config.steps.find { it.id == 'denoise' }.settings + [keepOutputInProject:true]]
    def retainedDefinition = [version:1, steps:[temporaryInput,temporaryPrep,keptDenoise],
                              links:[[source:'images',target:'prep',port:'IMAGES'],
                                     [source:'prep',target:'denoise',port:'IMAGES']]]
    def priorEntries = project.imageList*.ID.toSet()
    def retainedOutput = runExtra('temporary-and-kept-outputs',retainedDefinition,[transformedInputs[0]])
    assert retainedOutput.state == 'Finished' && retainedOutput.steps.denoise.state == 'Done' : retainedOutput
    assert retainedOutput.outputCleanup == [removed:1,retainedWithEdits:0] : retainedOutput
    def retentionRun = Path.of(retainedOutput.output)
    def keptEntries = project.imageList.findAll { !priorEntries.contains(it.ID) }
    assert keptEntries.size() == 1
    def keptData = keptEntries.first().readImageData()
    try { assert keptData.server.URIs.any { Path.of(it).startsWith(retentionRun.resolve('denoise')) } }
    finally { keptData.server.close() }
    assert project.imageList*.ID.toSet().containsAll(priorEntries)
    assert Files.isDirectory(retentionRun.resolve('prep/0001-0001-prepared.ome.zarr'))
    def reopenedProject = qupath.lib.projects.ProjectIO.loadProject(project.getPath().toFile(), BufferedImage.class)
    assert reopenedProject.imageList*.ID.toSet() == project.imageList*.ID.toSet()
    assert tool('workflow_read',[name:'temporary-and-kept-outputs']).steps.find { it.id == 'prep' }.settings.keepOutputInProject == false

    def failedRetention = [version:1,
        steps:[temporaryInput,temporaryPrep,[id:'calibration',kind:'CALIBRATION',x:500,y:90,settings:[x:-2,y:1]]],
        links:[[source:'images',target:'prep'],[source:'prep',target:'calibration']]]
    def beforeFailure = project.imageList*.ID.toSet()
    def retainedAfterFailure = runExtra('temporary-output-on-failure',failedRetention,[transformedInputs[0]])
    assert retainedAfterFailure.state == 'Failed' && retainedAfterFailure.steps.prep.state == 'Done'
    assert retainedAfterFailure.outputCleanup == [removed:1,retainedWithEdits:0]
    assert project.imageList*.ID.toSet() == beforeFailure
    assert Files.isDirectory(Path.of(retainedAfterFailure.output).resolve('prep'))
    println 'WORKFLOW_OUTPUT_RETENTION_OK'
    def inspectSettings = { String className, String title, def sample, Map settings, String key ->
        def loader = gui.getMenu('Extensions>CI Workflow', false).items.first().onAction.class.classLoader
        def adapter = Class.forName(className, true, loader)
        def method = adapter.getMethod('configure', QuPathGUI.class, Window.class, qupath.lib.images.ImageData.class, com.google.gson.JsonObject.class)
        def pending = new FutureTask({ method.invoke(null, gui, window, sample, json.toJsonTree(settings).asJsonObject) } as Callable)
        Platform.runLater(pending)
        println "Settings: " + title
        def popup = nativeWindow(title)
        assert onFx { popup.owner == window && !popup.icons.empty }
        if (className.endsWith('WorkflowAnalysis')) onFx {
            assert popup.scene.lookup('#analysis-output-tabs') == null
            def filename = popup.scene.lookup('#analysis-workflow-script-name')
            assert filename.text == 'channel-1-cell-counts.py'
            filename.text = 'cell-counts-edited.py'
            assert popup.scene.lookup('#analysis-source-info').text.startsWith(
                    'Example image · ' + gui.getDisplayedImageName(sample))
        }
        if (className.endsWith('WorkflowSegmentation')) onFx {
            popup.scene.root.applyCss()
            def tabs = popup.scene.root.lookup('.tab-pane')
            def initialTab = tabs.selectionModel.selectedItem
            assert tabs.tabs.any { it.text == 'Stardist' && !it.disable }
            tabs.tabs.findAll { !it.disable }.each { tab ->
                tabs.selectionModel.select(tab)
                popup.scene.root.applyCss()
                popup.scene.root.layout()
                assert popup.scene.root.lookupAll('.check-box').any {
                    it.text == 'Add shape and intensity measurements' && it.selected
                } : tab.text
                assertLabelsFit(popup.scene.root, title + ' · ' + tab.text)
            }
            tabs.selectionModel.select(initialTab)
        }
        def save = waitFor('save step') { onFx {
            popup.scene.root.applyCss()
            popup.scene.root.lookupAll('.button').find { it instanceof Button && it.text == 'Save step' && !it.disabled }
        } }
        onFx {
            popup.scene.root.applyCss()
            popup.scene.root.layout()
            assert save.graphic != null
            def cancel = popup.scene.root.lookupAll('.button').find { it instanceof Button && it.text == 'Cancel' }
            assert cancel != null && Math.abs(save.height - cancel.height) < 1.5
            assertLabelsFit(popup.scene.root, title)
            if (className.endsWith('WorkflowMeasureObjects')) {
                assert popup.scene.root.lookupAll('.check-box')*.text.toSet() == ['Shape features','Intensity features'].toSet()
                assert popup.scene.root.lookupAll('.text-field').empty
            }
            if (className.endsWith('WorkflowDeconvolution')) {
                assert popup.scene.lookup('#metadata-images')?.items?.size() == 1
                assert popup.scene.lookup('#override-na') != null
            }
            if (className.endsWith('WorkflowDenoise')) {
                def projection = popup.scene.root.lookupAll('.check-box').find { it.text == 'Create max-Z projection' }
                assert !projection.disabled
                projection.selected = true
            }
            if (className.endsWith('WorkflowUnmixing'))
                assert popup.scene.root.lookupAll('.label').any { it.text == 'New Float32 OME-Zarr project image and JSON report' }
            if (className.endsWith('WorkflowPixels')) {
                def resolution = popup.scene.lookup('#pixel-measurement-mode')
                assert resolution.value.name() == 'CLASSIFIER'
                resolution.selectionModel.selectLast()
                assert resolution.value.name() == 'FULL_RESOLUTION_WITH_ANNOTATIONS'
                def types = popup.scene.root.lookupAll('.radio-button')
                assert types*.text.toSet() == ['Annotations', 'Detections'].toSet()
                assert types.find { it.text == 'Annotations' }.selected
                types.find { it.text == 'Detections' }.fire()
                def options = popup.scene.root.lookupAll('.check-box')
                assert options*.text.containsAll(['Split objects', 'Delete existing objects',
                        'Create objects for ignored classes', 'Set new objects to selected', 'Add shape and intensity measurements'])
                assert options.find { it.text == 'Add shape and intensity measurements' }.selected
                options.find { it.text == 'Split objects' }.fire()
            }
        }
        onFx { save.fire() }
        def saved = pending.get(35, TimeUnit.SECONDS)
        assert saved?.has(key)
        if (className.endsWith('WorkflowPixels')) assert saved.get('measurementMode').asString == 'FULL_RESOLUTION_WITH_ANNOTATIONS'
        if (className.endsWith('WorkflowAnalysis')) assert saved.get('scriptName').asString == 'cell-counts-edited.py'
        if (className.endsWith('WorkflowDenoise')) assert saved.get('maxZ').asBoolean
        if (className.endsWith('WorkflowPixels')) {
            assert saved.get('detections').asBoolean
            assert saved.get('split').asBoolean
            assert saved.get('measurements').asBoolean
        }
    }
    def exampleOne = project.imageList[2].readImageData()
    def exampleTwo = fixtureEntry.readImageData()
    try {
        def dl = gui.getMenu('Extensions>CI Workflow', false).items.first().onAction.class.classLoader
        def decon = Class.forName('qupath.ext.cideconvolve.WorkflowDeconvolution', true, dl)
        def preview = new FutureTask({ decon.configureInputs(gui, window, null,
                json.toJsonTree([iterations:2]).asJsonObject, originals, true) } as Callable)
        Platform.runLater(preview)
        def sourceDialog = nativeWindow('CI Deconvolve')
        waitFor('source image metadata') { onFx {
            sourceDialog.scene.lookup('#metadata-source-preview') != null &&
                sourceDialog.scene.lookup('#metadata-images')?.items?.size() == originals.size()+1
        } }
        onFx {
            sourceDialog.scene.lookup('#metadata-images').selectionModel.select(1)
            sourceDialog.scene.root.lookupAll('.button').find { it.text == 'Save step' }.fire()
        }
        assert preview.get(30,TimeUnit.SECONDS).get('iterations').asInt == 2
        println 'WORKFLOW_SOURCE_METADATA_OK'
        inspectSettings('qupath.ext.citools.WorkflowCalibration','CI Tools · Calibration · Workflow settings',exampleTwo,
                pipeline.steps.find { it.id == 'calibrate' }.settings,'x')
        inspectSettings('qupath.ext.cidenoise.WorkflowDenoise','CI Denoise',exampleOne,config.steps[1].settings,'strength')
        inspectSettings('qupath.ext.cidl.WorkflowSegmentation','CI Deep Learning Segmentation · Prediction · Workflow settings',
                exampleOne,config.steps[2].settings,'engine')
        inspectSettings('qupath.ext.cianalysis.WorkflowAnalysis','CI Analysis · Workflow settings',exampleOne,
                config.steps.find { it.id == 'analysis' }.settings + [scriptName:'channel-1-cell-counts.py'],'script')
        inspectSettings('qupath.ext.cispectralunmixing.WorkflowUnmixing','CI Spectral Unmixing',exampleTwo,
                pipeline.steps.find { it.id == 'unmix' }.settings,'method')
        inspectSettings('qupath.ext.cideconvolve.WorkflowDeconvolution','CI Deconvolve',exampleTwo,
                pipeline.steps.find { it.id == 'deconv' }.settings,'iterations')
        inspectSettings('qupath.ext.cipixel.WorkflowPixels','CI Pixel Classifier · Load classifier · Workflow settings',exampleOne,
                pipeline.steps.find { it.id == 'pixel' }.settings,'classifier')
        inspectSettings('qupath.ext.ciworkflow.WorkflowImageCheck','Image Quality Check',exampleTwo,qc,'onFailure')
        inspectSettings('qupath.ext.ciworkflow.WorkflowImagePreparation','Image Preparation',exampleTwo,extraGraph.steps[2].settings,'projection')
        inspectSettings('qupath.ext.ciobjects.WorkflowObjects','CI Object Classifier · Workflow settings',exampleTwo,extraGraph.steps[3].settings,'classifier')
        inspectSettings('qupath.ext.cianalysis.ProjectExport','CI Analysis · Export',exampleTwo,exporter,'annotations')
        inspectSettings('qupath.ext.cianalysis.SaveResults','Save Results',exampleTwo,[pdf:true,pdfTables:true,pdfPlots:false],'pdf')
    } finally {
        exampleOne.server.close()
        exampleTwo.server.close()
    }
    println 'WORKFLOW_NATIVE_SETTINGS_OK'

    def objectSource = ImageServers.buildServer(root.resolve('prep-source.ome.tif').toUri())
    def objectFixture
    try { objectFixture = project.addImage(objectSource.getBuilder()) }
    finally { objectSource.close() }
    objectFixture.setImageName('Calibrated object metrics fixture')
    def objectData = objectFixture.readImageData()
    def fixtureClass = qupath.lib.objects.classes.PathClass
    def fixtureGeometry = qupath.lib.roi.ROIs
    def fixtureObjects = qupath.lib.objects.PathObjects
    def fixturePlanes = qupath.lib.regions.ImagePlane
    def firstPlane = fixturePlanes.getPlane(0, 0)
    def baseIds = [:]
    try {
        objectData.setImageType(qupath.lib.images.ImageData.ImageType.FLUORESCENCE)
        def tissue = fixtureObjects.createAnnotationObject(
                fixtureGeometry.createRectangleROI(8, 8, 20, 20, firstPlane), fixtureClass.fromString('Tissue'))
        tissue.setName('Reference tissue')
        objectData.hierarchy.addObject(tissue)
        [
            ['Inside',16,16,0,0,'Marker'], ['Inside pair',24,16,0,0,'Marker'],
            ['Outside',40,16,0,0,'Background'], ['Other Z',16,16,1,0,'Marker'],
            ['Other time',16,16,0,1,'Marker']
        ].each { name, x, y, z, t, classification ->
            def plane = fixturePlanes.getPlane(z, t)
            def cell = fixtureObjects.createCellObject(
                    fixtureGeometry.createRectangleROI(x - 4, y - 4, 8, 8, plane),
                    fixtureGeometry.createRectangleROI(x - 2, y - 2, 4, 4, plane), fixtureClass.fromString(classification), null)
            cell.setName(name)
            cell.measurementList.put('Cell: Signal: Mean',999d)
            objectData.hierarchy.addObject(cell)
            baseIds[name] = cell.ID
        }
        objectFixture.saveImageData(objectData)
    } finally { objectData.server.close() }
    project.syncChanges()
    def objectChecks = { entry, Closure check ->
        def loadedObjectImage = entry.readImageData()
        try { check(loadedObjectImage, loadedObjectImage.hierarchy.cellObjects.collectEntries { [(it.name):it] }) }
        finally { loadedObjectImage.server.close() }
    }
    def measures = [objectType:'CELLS',shapeFeatures:['AREA','LENGTH'],intensityStatistics:['MEAN','MAX'],
                    compartments:['CELL','NUCLEUS','CYTOPLASM'],channels:['Signal'],downsample:1]
    def boundary = [objectType:'CELLS',mode:'SIGNED_ANNOTATION_BOUNDARY',targetClass:'Tissue',measurementName:'Signed edge']
    def nearest = [objectType:'CELLS',mode:'NEAREST_DETECTION',targetClass:'Marker',measurementName:'Nearest marker']
    def labelSettings = [objectType:'CELLS',sourceClass:'Marker',valueSource:'MEASUREMENT',measurement:'Cell: Signal: Mean',
                         minimum:120,maximum:120,region:'INSIDE',annotationClass:'Tissue',action:'LABEL',labelClass:'Positive']
    def objectUi = objectFixture.readImageData()
    try {
        inspectSettings('qupath.ext.ciworkflow.WorkflowMeasureObjects','Measurements',objectUi,measures,'shape')
        inspectSettings('qupath.ext.ciworkflow.WorkflowExtraMeasurements','Extra Measurements',objectUi,boundary,'mode')
        inspectSettings('qupath.ext.ciworkflow.WorkflowFilterObjects','Filter and Label Objects',objectUi,labelSettings,'action')
    } finally { objectUi.server.close() }
    assert onFx { gui.openImageEntry(objectFixture) }
    def objectKinds = ['MEASURE_OBJECTS','EXTRA_MEASUREMENTS','FILTER_OBJECTS']
    def availableObjectSteps = tool('workflow_context',[:]).step_kinds.findAll { it.kind in objectKinds }
    assert availableObjectSteps.size() == 3 && availableObjectSteps.every {
        it.inputs == ['IMAGES','OBJECTS','MEASUREMENTS'] && it.outputs == ['OBJECTS','MEASUREMENTS']
    }
    def objectInput = [id:'images',kind:'INPUT',x:20,y:90,settings:[:]]
    def measurementSteps = [
        objectInput,
        [id:'measure',kind:'MEASURE_OBJECTS',x:250,y:90,settings:measures],
        [id:'boundary',kind:'SPATIAL_MEASUREMENTS',x:480,y:90,settings:boundary],
        [id:'nearest',kind:'SPATIAL_MEASUREMENTS',x:710,y:90,settings:nearest],
        [id:'label',kind:'FILTER_OBJECTS',x:940,y:90,settings:labelSettings],
        [id:'analysis',kind:'ANALYSIS',x:1170,y:90,settings:[annotations:false,detections:true,script:'''import csv,json,sys
from pathlib import Path
p = Path(sys.argv[1])
source = json.loads(p.read_text(encoding="utf-8"))["sources"]["detections"]
with (p.parent / source["path"]).open(encoding=source["encoding"], newline="") as file:
    rows = {row["Name"]: row for row in csv.DictReader(file, delimiter=source["delimiter"])}
assert len(rows) == 5
assert rows["Inside"]["Classification"] == "Positive"
assert float(rows["Inside"]["Cell: Signal: Mean"]) == 120
assert abs(float(rows["Inside"]["Nearest marker (µm)"]) - 3.6) < 1e-5
print("OBJECT_STEP_PIPELINE_OK")
''']]
    ]
    def links = [[source:'images',target:'measure',port:'IMAGES'],
                 [source:'measure',target:'boundary',port:'OBJECTS'],
                 [source:'boundary',target:'nearest',port:'MEASUREMENTS'],
                 [source:'nearest',target:'label',port:'MEASUREMENTS'],
                 [source:'label',target:'analysis',port:'MEASUREMENTS']]
    def processed = runExtra('native-object-step-pipeline',[version:1,steps:measurementSteps,links:links],[objectFixture])
    assert processed.state == 'Finished' : processed
    def objectRun = Path.of(processed.output)
    assert objectRun.parent == projectFolder.resolve('ci-workflows/native-object-step-pipeline/runs')
    def report = { folder, String relative -> json.fromJson(Files.readString(folder.resolve(relative)), List).first() }
    assert report(objectRun,'measure/measurements.json').measuredObjects == 6
    assert report(objectRun,'measure/measurements.json').channels == ['Nuclei','Signal']
    assert report(objectRun,'boundary/extra-measurements.json').withoutTarget == 2
    assert report(objectRun,'nearest/extra-measurements.json').withoutTarget == 2
    assert report(objectRun,'label/object-filter.json').changedObjects == 2
    def nearValue = { double value, double expected -> Math.abs(value - expected) < 1e-5 }
    objectChecks(objectFixture) { objectImage, cells ->
        assert cells.collectEntries { name, cell -> [(name):cell.ID] } == baseIds
        def inside = cells.Inside.measurementList
        assert inside.get('Cell: Signal: Mean') == 120
        assert nearValue(inside.get('Nucleus: Signal: Mean'),120)
        assert nearValue(inside.get('Cytoplasm: Signal: Max'),120)
        assert inside.get('Cell: Nuclei: Mean') == 90
        assert inside.names.any { it.toLowerCase().contains('area') && nearValue(inside.get(it),14.976d) }
        assert nearValue(inside.get('Signed edge (µm)'),-3.6d)
        assert nearValue(cells['Inside pair'].measurementList.get('Signed edge (µm)'),-1.8d)
        assert nearValue(cells.Outside.measurementList.get('Signed edge (µm)'),5.4d)
        assert nearValue(inside.get('Nearest marker (µm)'),3.6d)
        assert nearValue(cells['Inside pair'].measurementList.get('Nearest marker (µm)'),3.6d)
        assert nearValue(cells.Outside.measurementList.get('Nearest marker (µm)'),7.2d)
        assert cells['Other Z'].measurementList.get('Cell: Signal: Mean') == 240
        assert cells['Other time'].measurementList.get('Cell: Signal: Mean') == 360
        for (def name : ['Other Z','Other time']) {
            assert !cells[name].measurementList.containsKey('Nearest marker (µm)')
            assert !cells[name].measurementList.containsKey('Signed edge (µm)')
        }
        assert cells.Inside.pathClass.toString() == 'Positive'
        assert cells['Inside pair'].pathClass.toString() == 'Positive'
        assert cells.Outside.pathClass.toString() == 'Background'
    }
    assert onFx {
        gui.imageData.hierarchy.cellObjects.find { it.name == 'Inside' }.pathClass.toString() == 'Positive'
    }
    new java.util.zip.ZipFile(objectRun.resolve('analysis/analysis.zip').toFile()).withCloseable { zip ->
        assert zip.getInputStream(zip.getEntry('text.txt')).getText('UTF-8').contains('OBJECT_STEP_PIPELINE_OK')
    }
    def runObjectStep = { String name, String kind, Map settings, entry ->
        runExtra(name,[version:1,steps:[objectInput,[id:'objects',kind:kind,x:250,y:90,settings:settings]],
                       links:[[source:'images',target:'objects',port:'IMAGES']]],[entry])
    }
    def many = [shape:false, intensity:false, distance:true, distances:[
        boundary + [measurementName:'Boundary together'],
        nearest + [targetClass:'Positive',measurementName:'Neighbor together'],
        nearest + [targetClass:'Absent',measurementName:'Absent together']]]
    def multiResult = runObjectStep('multiple-distance-rules','EXTRA_MEASUREMENTS',many,objectFixture)
    assert multiResult.state == 'Finished' : multiResult
    def outputRules = report(Path.of(multiResult.output),'objects/extra-measurements.json').distances
    assert outputRules*.measurement == ['Boundary together (µm)','Neighbor together (µm)','Absent together (µm)']
    assert outputRules*.withoutTarget == [2,2,5]
    objectChecks(objectFixture) { image, cells ->
        for (def cell : cells.values()) {
            def ml = cell.measurementList
            assert !ml.containsKey('Absent together (µm)')
            assert ml.containsKey('Signed edge (µm)') == ml.containsKey('Boundary together (µm)')
            if(ml.containsKey('Signed edge (µm)')) assert ml.get('Signed edge (µm)') == ml.get('Boundary together (µm)')
        }
        assert nearValue(cells.Inside.measurementList.get('Neighbor together (µm)'),3.6d)
    }
    println 'WORKFLOW_MULTIPLE_DISTANCES_OK'
    def unsigned = runObjectStep('unsigned-boundary','SPATIAL_MEASUREMENTS',
            boundary + [mode:'ANNOTATION_BOUNDARY',measurementName:'Edge magnitude'],objectFixture)
    assert unsigned.state == 'Finished'
    def missing = runObjectStep('nearest-without-target','SPATIAL_MEASUREMENTS',nearest + [targetClass:'Absent'],objectFixture)
    assert missing.state == 'Finished'
    assert report(Path.of(missing.output),'objects/extra-measurements.json').withoutTarget == 5
    objectChecks(objectFixture) { objectImage, cells ->
        assert nearValue(cells.Inside.measurementList.get('Edge magnitude (µm)'),3.6d)
        assert cells.values().every { !it.measurementList.containsKey('Nearest marker (µm)') }
    }
    def roiMeasured = runObjectStep('annotation-intensity','MEASURE_OBJECTS',
            measures + [objectType:'ANNOTATIONS',shapeFeatures:[],intensityStatistics:['MEAN'],compartments:[]],objectFixture)
    assert roiMeasured.state == 'Finished'
    objectChecks(objectFixture) { objectImage, cells ->
        def values = objectImage.hierarchy.annotationObjects.first().measurementList
        assert values.names.any { it.contains('Signal') && nearValue(values.get(it),120d) }
    }
    def noChannel = runObjectStep('missing-object-channel','MEASURE_OBJECTS',measures + [channels:['Absent']],objectFixture)
    assert noChannel.state == 'Finished' : noChannel
    def extras = runObjectStep('extended-measurements','EXTRA_MEASUREMENTS',
            [shape:true,intensity:true,spatial:true,radius:5,colocalization:true,relationships:true],objectFixture)
    assert extras.state == 'Finished' : extras
    objectChecks(objectFixture) { image, cells ->
        def values = cells.Inside.measurementList
        assert values.get('Extra: Pixel count') == 64
        assert values.get('Extra: Nucleus: Pixel count') == 16
        assert values.get('Extra: Cytoplasm: Pixel count') == 48
        assert values.get('Extra: Signal: Sum') == 7680
        assert values.get('Extra: Signal: MAD') == 0
        assert values.get('Extra: Signal: P90') == 120
        assert values.get('Extra: Neighbor count') == 1
        assert values.get('Extra: Touching neighbors') == 1
        assert nearValue(values.get('Extra: Shared boundary (µm)'), 4.16)
        assert nearValue(values.get('Extra: Nearest neighbor (µm)'), 3.6)
        assert values.get('Extra: Overlap fraction of source') == 1
        assert !values.containsKey('Extra: Nuclei × Signal: Pearson r')
        assert values.get('Extra: Nuclei × Signal: Paired samples') == 64
        assert cells['Other Z'].measurementList.get('Extra: Neighbor count') == 0
    }
    objectChecks(objectFixture) { objectImage, cells -> assert cells.Inside.measurementList.get('Cell: Signal: Mean') == 120 }
    def invalidFilter = [version:1,steps:[objectInput,[id:'objects',kind:'FILTER_OBJECTS',x:250,y:90,settings:[action:'REMOVE']]],
                         links:[[source:'images',target:'objects',port:'IMAGES']]]
    assert tool('workflow_save',[name:'invalid-object-filter',workflow:invalidFilter]).saved
    assert tool('workflow_validate',[name:'invalid-object-filter']).objects.any { it.message.contains('Set a source class') }
    def removedObjects = runObjectStep('remove-outside-objects','FILTER_OBJECTS',
            [objectType:'CELLS',valueSource:'AREA_MICRONS',minimum:14,maximum:16,region:'OUTSIDE',
             annotationClass:'Tissue',action:'REMOVE'],objectFixture)
    assert removedObjects.state == 'Finished'
    assert report(Path.of(removedObjects.output),'objects/object-filter.json').changedObjects == 1
    assert report(Path.of(removedObjects.output),'objects/object-filter.json').skippedMissingData == 2
    objectChecks(objectFixture) { objectImage, cells ->
        assert cells.keySet() == ['Inside','Inside pair','Other Z','Other time'].toSet()
        assert objectImage.hierarchy.annotationObjects.size() == 1
    }
    def uncalibratedServer = ImageServers.buildServer(root.resolve('calibration-tz.ome.tif').toUri())
    def uncalibrated
    try { uncalibrated = project.addImage(uncalibratedServer.getBuilder()) }
    finally { uncalibratedServer.close() }
    uncalibrated.setImageName('Uncalibrated coincident centroids')
    def pixelObjectsData = uncalibrated.readImageData()
    try {
        assert !pixelObjectsData.server.pixelCalibration.hasPixelSizeMicrons()
        [['Same A',10,'Marker'],['Same B',10,'Marker'],['Far',18,'Other']].each { name, x, classification ->
            def object = fixtureObjects.createDetectionObject(
                    fixtureGeometry.createRectangleROI(x, 10, 4, 4, firstPlane), fixtureClass.fromString(classification))
            object.setName(name)
            pixelObjectsData.hierarchy.addObject(object)
        }
        uncalibrated.saveImageData(pixelObjectsData)
    } finally { pixelObjectsData.server.close() }
    project.syncChanges()
    def pixelDistances = runObjectStep('coincident-centroids-pixels','SPATIAL_MEASUREMENTS',
            nearest + [objectType:'DETECTIONS'],uncalibrated)
    assert pixelDistances.state == 'Finished'
    assert report(Path.of(pixelDistances.output),'objects/extra-measurements.json').unit == 'px'
    def pixelDistancesData = uncalibrated.readImageData()
    try {
        def distance = pixelDistancesData.hierarchy.detectionObjects.collectEntries {
            [(it.name):it.measurementList.get('Nearest marker (px)')]
        }
        assert distance == ['Same A':0d,'Same B':0d,'Far':8d]
    } finally { pixelDistancesData.server.close() }
    println 'WORKFLOW_OBJECT_STEPS_OK'
    onFx {
        def objectMenu = gui.getMenu('Extensions>CI Object Classifier', false)
        assert objectMenu.items*.text.containsAll(['Apply Object Classifier…','Train Object Classifier…','Open example Groovy script','Open documentation'])
        objectMenu.items.first().fire()
    }
    def objectWindow = nativeWindow('CI Object Classifier')
    onFx {
        assert objectWindow.scene.root.lookup('#ci-objects-classifier').items.contains('Native test classifier')
        assert objectWindow.scene.root.lookupAll('.button').any { it.text == 'Choose images…' && it.graphic != null }
        objectWindow.hide()
    }
    onFx {
        def analyze = gui.getMenu('Extensions>CI Analysis', false).items.find { it.text?.startsWith('Open Analysis') }
        assert gui.openImageEntry(project.imageList[2])
        analyze.fire()
    }
    waitFor('both providers available') {
        def names = rpc('tools/list',[:]).tools*.name
        names.containsAll(['workflow_run','get_context','list_scripts'])
    }
    assert tool('get_context',[:]).contract.contains('CI Analysis')
    assert tool('list_scripts',[:]).scripts.isEmpty()
    def savedScript = tool('write_script',[name:'shared-check.py',source:'print("SHARED_MCP_ANALYSIS_OK")'])
    def working = tool('request_run',[request_id:savedScript.request_id,sources:['annotations']])
    def analysis = waitFor('CI Analysis run through the shared MCP server') {
        def response = tool('get_status',[request_id:working.request_id])
        response.status != 'running' ? response : null
    }
    assert analysis.status == 'finished' : analysis
    assert tool('get_results',[request_id:working.request_id]).text.contains('SHARED_MCP_ANALYSIS_OK')
    println 'WORKFLOW_SHARED_MCP_OK'

    def scriptSource = '''
assert getProject() != null
assert getCurrentImageData() != null
def plane = ImagePlane.getDefaultPlane()
def annotation = PathObjects.createAnnotationObject(ROIs.createRectangleROI(15, 15, 20, 20, plane))
annotation.setName("Groovy sample")
annotation.getMeasurementList().put("Groovy score", 17.0d)
addObject(annotation)
println "WORKFLOW_GROOVY_IMAGE " + getCurrentImageName()
'''
    def scriptSettings = [scriptName:'add-groovy-sample.groovy', script:scriptSource]
    inspectSettings('qupath.ext.ciworkflow.WorkflowGroovy','QuPath Script · Workflow settings',null,scriptSettings,'script')
    assert onFx { gui.openImageEntry(originals[0]) }
    def scriptGraph = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'groovy',kind:'GROOVY',x:260,y:90,settings:scriptSettings],
        [id:'analysis',kind:'ANALYSIS',x:520,y:90,settings:[annotations:true,detections:false,python:'',script:'''import csv,json,sys
from pathlib import Path
p = Path(sys.argv[1])
source = json.loads(p.read_text(encoding="utf-8"))["sources"]["annotations"]
with (p.parent / source["path"]).open(encoding=source["encoding"], newline="") as file:
    rows = list(csv.DictReader(file, delimiter=source["delimiter"]))
assert len(rows) == 2 and len({row["Project Entry ID"] for row in rows}) == 2
assert all(row["Name"] == "Groovy sample" and float(row["Groovy score"]) == 17 for row in rows)
print("GROOVY_MEASUREMENTS_OK")
''']]], links:[[source:'images',target:'groovy',port:'IMAGES'],
        [source:'groovy',target:'analysis',port:'MEASUREMENTS']]]
    def scripted = runExtra('native-groovy-step',scriptGraph,originals)
    assert scripted.state == 'Finished' : scripted
    def groovyFolder = Path.of(scripted.output).resolve('groovy')
    assert Files.readString(groovyFolder.resolve(scriptSettings.scriptName)) == scriptSource
    def groovyLog = Files.readString(groovyFolder.resolve('script.log'))
    assert groovyLog.readLines().count { it.startsWith('WORKFLOW_GROOVY_IMAGE') } == 2
    new java.util.zip.ZipFile(Path.of(scripted.output).resolve('analysis/analysis.zip').toFile()).withCloseable { zip ->
        assert zip.getInputStream(zip.getEntry('text.txt')).getText('UTF-8').contains('GROOVY_MEASUREMENTS_OK')
    }
    assert onFx {
        gui.imageData.hierarchy.annotationObjects.any { it.name == 'Groovy sample' } && !gui.imageData.isChanged()
    }
    def failingSource = scriptGraph.steps[1] + [settings:[scriptName:'test-failure.groovy',
        script:'getAnnotationObjects().first().setName("Should not be saved"); throw new IllegalStateException("test failure")']]
    def failedScript = runExtra('native-groovy-failure',
        [version:1,steps:[scriptGraph.steps[0],failingSource],links:[scriptGraph.links[0]]],[originals[0]])
    assert failedScript.state == 'Failed' && failedScript.message.contains('test failure')
    def unchanged = originals[0].readImageData()
    try { assert unchanged.hierarchy.annotationObjects*.name == ['Groovy sample'] }
    finally { unchanged.server.close() }
    def invalidScript = [version:1,steps:[scriptGraph.steps[0],scriptGraph.steps[1] +
        [settings:[scriptName:'../outside.groovy',script:'println 1']]], links:[scriptGraph.links[0]]]
    assert tool('workflow_save',[name:'invalid-groovy-name',workflow:invalidScript]).saved
    assert tool('workflow_validate',[name:'invalid-groovy-name']).groovy.any { it.level == 'error' }
    println 'WORKFLOW_GROOVY_OK'
    def workflowLabel = { window.scene.lookup('#workflow-name') }
    def enterName = { String title, String value ->
        def dialog = nativeWindow(title)
        onFx {
            def box = dialog.scene.root
            box.applyCss()
            box.lookup('.text-field').text = value
            box.lookupButton(box.buttonTypes.find{it.text=="Save"}).fire()
        }
    }
    Platform.runLater { window.scene.lookup('#workflow-save-as').fire() }
    enterName('Save workflow as', 'A copy with a descriptive workflow name')
    waitFor('Save As wrote the copy') {
        Files.isRegularFile(projectFolder.resolve('ci-workflows/A copy with a descriptive workflow name.json'))
    }
    assert onFx { workflowLabel() instanceof javafx.scene.control.Label &&
            workflowLabel().text == 'A copy with a descriptive workflow name' }
    onFx {
        window.scene.root.lookupAll('.button').find { it.text == 'New' }.fire()
        assert workflowLabel().text == 'Untitled'
        window.width = 980
    }
    waitFor('narrow graph rendered') { onFx {
        graph.engine.executeScript("document.querySelectorAll('.node').length") == 4 &&
            graph.engine.executeScript("document.querySelector('#viewport').offsetWidth") < 850
    } }
    def arrangeRows = {
        Platform.runLater { window.scene.lookup('#workflow-auto-arrange').fire() }
        def arrangeDialog=nativeWindow('Auto Arrange')
        onFx {
            assert !arrangeDialog.icons.empty && arrangeDialog.scene.root.header.graphic
            assert arrangeDialog.scene.lookup('#arrange-resize').selected
            assert !arrangeDialog.scene.lookup('#arrange-groups').selected
            arrangeDialog.scene.lookup('#arrange-layout').selectionModel.selectLast()
            arrangeDialog.scene.lookup('#arrange-spacing').selectionModel.selectFirst()
            arrangeDialog.scene.lookup('#arrange-apply').fire()
        }
    }
    sendCommand(['route','images/denoise/IMAGES',[[x:7000,y:6200]]])
    waitFor('manual routing point') { snapshot().workflow.editor.routes.size()==1 }
    def manualLayout=snapshot().workflow
    // An anchor beyond the input needs a detour back to the input socket.
    // The original point stays both visible and saved.
    waitFor('unsafe bend detoured') { onFx { graph.engine.executeScript("""
        (()=>{const edge=document.querySelector('.end-grip[data-source=images][data-target=denoise]').edge;
        return edge.savedPoints[0]?.x===7000 && !edge.blocked && edge.points.some(p=>p.x===7000 && p.y===6200) && edge.trace.length>=3})()
    """) } }
    sendCommand(['route','images/denoise/IMAGES',[[x:253,y:108]]])
    waitFor('safe bend stored') { snapshot().workflow.editor.routes.values().first().first().x==253 }
    manualLayout=snapshot().workflow
    waitFor('visible manual routing point') { onFx { graph.engine.executeScript("!!document.querySelector('.route.point')") } }
    Platform.runLater { window.scene.lookup('#workflow-auto-arrange').fire() }
    def onlyDialog=nativeWindow('Auto Arrange')
    onFx {
        onlyDialog.scene.lookup('#arrange-groups').selected=true
        onlyDialog.scene.lookup('#arrange-route-only').fire()
    }
    waitFor('route only cleared old points') { snapshot().workflow.editor.routes.isEmpty() }
    def routedLayout=snapshot().workflow
    assert manualLayout.steps==routedLayout.steps && manualLayout.links==routedLayout.links
    assert manualLayout.editor.boxes==routedLayout.editor.boxes && manualLayout.editor.groups==routedLayout.editor.groups
    onFx {window.scene.lookup('#workflow-undo').fire()}
    waitFor('undo routing') { snapshot().workflow == manualLayout }
    // Schedule clicks in WebKit, outside the Java -> JavaScript call stack.
    def toggleSnap = { boolean wanted ->
        onFx {graph.engine.executeScript("setTimeout(()=>document.querySelector('#snap-grid').click(),40);true")}
        waitFor('grid checkbox') { onFx {graph.engine.executeScript("document.querySelector('#snap-grid').checked")==wanted} }
    }
    toggleSnap(false)
    toggleSnap(true)
    waitFor('align to grid') { snapshot().workflow.steps.every { it.x%20==0 && it.y%20==0 } }
    assert snapshot().workflow.editor.routes == manualLayout.editor.routes
    toggleSnap(false)
    onFx {window.scene.lookup('#workflow-undo').fire()}
    waitFor('undo grid') { snapshot().workflow == manualLayout }
    println 'WORKFLOW_ROUTE_AND_SNAP_OK'
    arrangeRows()
    def narrow = waitFor('Auto Arrange wrapped the row') {
        def stages = snapshot().workflow.steps
        stages*.y.toSet().size() > 1 && stages.groupBy { it.y }.values().any { it.size() > 1 } ? stages : null
    }
    assert narrow*.id == ['images','denoise','segment','analysis']
    assert snapshot().workflow.editor.routes.values().flatten().every { it.x < 7000 && it.y < 6200 }
    assert snapshot().workflow.editor.routes.size()>=1
    onFx { window.width = 1640 }
    waitFor('wide graph viewport') { onFx {
        graph.engine.executeScript("document.querySelector('#viewport').offsetWidth") > 1150
    } }
    arrangeRows()
    def wide = waitFor('Auto Arrange placed steps in one row') {
        def stages = snapshot().workflow.steps
        stages*.y.toSet().size() == 1 && stages*.x == stages*.x.sort(false) ? stages : null
    }
    Platform.runLater { window.scene.lookup('#workflow-save').fire() }
    enterName('Save workflow', 'Arranged workflow')
    def arrangedFile = projectFolder.resolve('ci-workflows/Arranged workflow.json')
    waitFor('first Save wrote the arranged workflow') { Files.isRegularFile(arrangedFile) }
    def arranged = json.fromJson(Files.readString(arrangedFile), Map)
    assert arranged.steps*.x == wide*.x && arranged.steps*.y == wide*.y
    assert arranged.editor.routes.isEmpty()
    assert !Files.exists(runFolder.resolve("reuse-v1.json"))
    assert onFx { window.scene.lookup('#workflow-reuse') == null && graph.engine.executeScript("!document.querySelector('.until')") }
    assert arranged.editor.groups.isEmpty()
    assert arranged.editor.boxes.values().every { !it.preview && it.width == 219 && it.extra == 0 }
    println 'WORKFLOW_AUTO_ARRANGE_OK'
    onFx { window.scene.root.lookupAll('.button').find { it.text == 'New' }.fire() }
    sendCommand(['move','images',40,70])
    waitFor('unsaved position') { snapshot().workflow.steps.find { it.id == 'images' }.x == 40 }
    Platform.runLater {
        javafx.event.Event.fireEvent(window, new javafx.stage.WindowEvent(window, javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST))
    }
    waitFor('inline close prompt') { onFx { window.scene.lookup('#workflow-confirm-save')?.visible } }
    Platform.runLater {
        def box = window.scene.lookup('#workflow-close-prompt')
        assert box.lookupAll('.button')*.text.toSet() == ['Save','Discard','Cancel'].toSet()
        window.scene.lookup('#workflow-confirm-save').fire()
    }
    enterName('Save workflow', 'Save before closing')
    waitFor('saved when closing') {
        Files.isRegularFile(projectFolder.resolve('ci-workflows/Save before closing.json')) && onFx { !window.showing }
    }
    onFx { gui.getMenu('Extensions>CI Workflow', false).items.first().fire() }
    graph=onFx{window.scene.lookup('#workflow-graph')}
    waitFor('saved workflow reopened with controls enabled') { onFx {
        window.showing && !graph.disabled && graph.opacity==1 && workflowLabel().text=='Save before closing'
    } }
    onFx {
        def recent = window.scene.lookup('#workflow-recent')
        recent.show()
        assert recent.items.first().text == 'Save before closing.json'
        recent.hide()
    }
    println 'WORKFLOW_RECENT_AND_CLOSE_SAVE_OK'
} finally {
    if (client != null) client.destroy()
    try { onFx { Window.windows.toList().reverseEach { it.hide() } } }
    finally { Platform.exit() }
}
