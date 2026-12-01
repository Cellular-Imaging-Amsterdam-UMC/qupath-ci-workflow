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
        assert groups.size() == 10
        assert groups.every { group ->
            group.items.findAll { !(it instanceof javafx.scene.control.SeparatorMenuItem) }.every { it.graphic != null }
        }
        println 'WORKFLOW_MENU_ICONS_OK'
        def menu = gui.getMenu('Extensions>CI Workflow', false)
        assert menu?.items?.first()
        menu.items.first().fire()
    }
    def window = waitFor('CI Workflow stage') { onFx { Window.windows.find { it instanceof Stage && it.showing && it.title == 'CI Workflow' } } }
    def graph = onFx { window.scene.root.center }
    def nodeCount = waitFor('four rendered Rete cards') {
        String location = onFx { graph.engine.location }
        if (!location?.startsWith('http://127.0.0.1:')) return false
        URI.create(location + 'rendered').toURL().text.trim() == '4'
    }
    assert nodeCount
    assert onFx { !window.icons.isEmpty() }
    println 'WORKFLOW_RETE_OK'
    def baseUrl = onFx { graph.engine.location }
    def nativeWindow = { String title ->
        waitFor(title) { onFx { Window.windows.find { it instanceof Stage && it.showing && it.title == title } } }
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
    sendCommand(['configure','images'])
    def picker = nativeWindow('Workflow images')
    onFx {
        picker.scene.root.applyCss()
        picker.scene.root.layout()
        assert picker.scene.root.lookupAll('.list-view').size() >= 2
        picker.scene.root.content.targetItems.setAll(originals)
        picker.scene.root.lookupButton(ButtonType.APPLY).fire()
    }
    def help = onFx { window.scene.root.lookupAll('.button').find { it.text == 'AI Help' } }
    assert help?.graphic != null
    onFx { help.fire() }
    def ai = nativeWindow('CI Workflow · AI Help')
    assert onFx { ai.scene.root.lookupAll('.button').any { it.text == 'Copy prompt' && it.graphic != null } }
    onFx { ai.hide() }
    println 'WORKFLOW_PICKER_AND_AI_HELP_OK'
    def snapshot = { json.fromJson(URI.create(baseUrl + 'state').toURL().text, Map) }
    def initial = snapshot()
    assert initial.workflow.steps.find { it.kind == 'SEGMENTATION' }.outputs.toSet() == ['OBJECTS','MEASUREMENTS'].toSet()
    assert initial.workflow.steps.find { it.kind == 'ANALYSIS' }.issues.any { it.message.contains('measurements') }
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
        [id:'denoise', kind:'DENOISE', x:225, y:90, settings:[format:'OME_TIFF', maxZ:false, tileSize:128, overlap:32,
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
assert {row["CI Workflow step"] for row in rows} == {"segment", "segment-2"}
assert len({row["Object ID"] for row in rows}) == len(rows)
print("AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS", len(rows))
from PIL import Image
output=p.parent/"output"
with (output/"measurement.csv").open("w",encoding="utf-8",newline="") as f:
    writer=csv.writer(f)
    writer.writerow(["Metric","Value","Background","Count","Group","Check","Final column"])
    writer.writerow(["Rows",len(rows),2,3,"A",True,"RIGHTMOST_CELL"])
    for i in range(125):
        writer.writerow(["Region "+str(i+1),i,2,3,"A",True,"FINAL_ROW" if i==124 else "Sample"])
Image.new("RGB",(24,18),(15,110,92)).save(output/"plot.png")
Image.new("RGB",(18,24),(48,92,70)).save(output/"overlay.png")
(output/"plot.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg" width="24" height="18"><rect width="24" height="18" fill="green"/></svg>',encoding="utf-8")
(output/"vector.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg" width="240" height="140" viewBox="0 0 240 140"><rect x="10" y="10" width="220" height="120" fill="#177a66"/><circle cx="120" cy="70" r="36" fill="#f9db73"/></svg>',encoding="utf-8")
(output/"results.json").write_text(json.dumps({"version":1,"items":[
    {"kind":"table","path":"measurement.csv","title":"Measurement table"},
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
    config.links.add([source:'analysis',target:'save-results',port:'RESULTS'])
    Files.createDirectory(projectFolder.resolve('ci-workflows'))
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
    assert tool('ci_list_skills',[:])*.name.toSet().size() == 10
    assert tool('ci_read_skill',[name:'qupath-ci-object-classifier']).content.contains('OBJECT_CLASSIFIER')
    def skills = rpc('resources/list',[:]).resources
    assert skills.size() == 10
    assert tool('ci_read_skill',[name:'qupath-ci-denoise']).content.contains('FluoResFM')
    assert rpc('resources/read',[uri:'qupath-ci-skill://qupath-ci-workflow/SKILL.md']).contents[0].text.contains('MEASUREMENTS')
    println 'WORKFLOW_SKILLS_OK'
    assert tool('workflow_context',[:]).images.size() == 2
    assert tool('workflow_read',[name:'integration']).steps.size() == 6
    assert tool('workflow_run',[name:'integration',image_ids:originals*.ID]).state == 'Running'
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
    println 'WORKFLOW_BATCH_AND_MCP_OK'
    def runFolder = Path.of(finish.output)
    assert runFolder.parent == projectFolder.resolve('integration/runs')
    assert runFolder.fileName.toString() ==~ /\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}-\d{3}(-\d+)?/
    def savedFolder = runFolder.resolve('save-results/results')
    def resultsReport = json.fromJson(Files.readString(savedFolder.resolve('results.json')), Map)
    assert resultsReport.analyses*.step == ['analysis']
    def savedAnalysis = resultsReport.analyses[0]
    assert Files.readString(savedFolder.resolve(savedAnalysis.text)).startsWith('AGGREGATE_TWO_IMAGES_TWO_SEGMENTATIONS')
    assert savedAnalysis.items*.kind == ['table','plot','plot','image']
    assert savedAnalysis.items.every { Files.size(savedFolder.resolve(it.path)) > 0 }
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
    baseUrl = waitFor('reopened workflow graph') { onFx {
        def url = graph.engine.location
        url?.startsWith('http://127.0.0.1:') ? url : null
    } }
    waitFor('reopened workflow publishes the previous result') { snapshot().run?.results == ['analysis'] }
    println 'WORKFLOW_RESULTS_AND_WINDOWS_OK'
    def silent = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'analysis',kind:'ANALYSIS',x:260,y:90,settings:[annotations:false,detections:true,python:'',script:'pass']],
        [id:'save',kind:'SAVE_RESULTS',x:520,y:90,settings:[:]]],
        links:[[source:'images',target:'analysis',port:'IMAGES'],[source:'analysis',target:'save',port:'RESULTS']]]
    assert tool('workflow_save',[name:'silent-analysis',workflow:silent]).saved
    tool('workflow_run',[name:'silent-analysis',image_ids:[project.imageList[2].ID]])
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
        links:silent.links + [[source:'images',target:'independent',port:'IMAGES'], [source:'independent',target:'save',port:'RESULTS']]]
    assert tool('workflow_save',[name:'Two analyses',workflow:twoScripts]).saved
    tool('workflow_run',[name:'Two analyses.json',image_ids:[project.imageList[2].ID]])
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
    println 'WORKFLOW_SAVE_RESULTS_OK'
    assert finish.steps.segment.state == 'Done'
    def badSettings = json.fromJson(json.toJson(config), Map)
    badSettings.steps.find { it.id == 'segment' }.settings.measurements = false
    assert tool('workflow_save',[name:'missing-measurements',workflow:badSettings]).saved
    assert tool('workflow_validate',[name:'missing-measurements']).analysis.any { it.level=='error' }
    def invalid = rpc('tools/call',[name:'workflow_run',arguments:[name:'missing-measurements',image_ids:originals*.ID]])
    assert invalid.isError && invalid.content[0].text.contains('measurements')
    def bypass = [version:1, steps:[
        [id:'images',kind:'INPUT',x:20,y:90,settings:[:]],
        [id:'bypass',kind:'DENOISE',x:282,y:90,settings:[:],bypass:true]],
        links:[[source:'images',target:'bypass',port:'IMAGES']]]
    assert tool('workflow_save',[name:'bypass',workflow:bypass]).saved
    tool('workflow_run',[name:'bypass',image_ids:originals*.ID])
    def bypassed = waitFor('bypassed step') {
        def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    assert bypassed.state == 'Finished' && bypassed.steps.bypass.state == 'Bypassed'
    assert project.imageList.size() == 4
    def reversed = [version:1, steps:config.steps.findAll { it.id in ['images','segment','denoise'] },
        links:[[source:'images',target:'segment',port:'IMAGES'],[source:'segment',target:'denoise',port:'IMAGES']]]
    def graphClass = window.scene.root.center.class.classLoader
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
    tool('workflow_run',[name:'failure',image_ids:originals*.ID])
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
        [id:'unmix',kind:'UNMIX',x:225,y:90,settings:[method:'MANUAL',channels:[0,1],forwardAlpha:0.12,
                reverseAlpha:0,alphaLimit:0,iterations:0,clipNegative:true]],
        [id:'deconv',kind:'DECONVOLVE',x:430,y:90,settings:[outputFormat:'ome-tiff',iterations:2,device:'cpu']],
        [id:'pixel',kind:'PIXELS',x:635,y:90,settings:[classifier:'Workflow threshold',detections:false,
                minimumArea:0,minimumHole:0]]],
        links:[[source:'images',target:'calibrate'],[source:'calibrate',target:'unmix'],[source:'unmix',target:'deconv'],[source:'deconv',target:'pixel']]]
    assert tool('workflow_save',[name:'other-blocks',workflow:pipeline]).saved == 'other-blocks.json'
    assert tool('workflow_run',[name:'other-blocks',image_ids:[fixtureEntry.ID]]).state == 'Running'
    def tested = waitFor('optional block outputs') {
        def report = tool('workflow_status',[:]); report.state != 'Running' ? report : null
    }
    println json.toJson(tested)
    assert tested.state == 'Finished' : tested
    assert tested.steps.every { id, state -> state.state == 'Done' && state.fraction == 1 }
    assert project.imageList.size() == 7
    def savedImage = project.imageList.last().readImageData()
    try { assert !savedImage.hierarchy.annotationObjects.isEmpty() }
    finally { savedImage.server.close() }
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
    tool('workflow_run',[name:'calibration-tz',image_ids:[timed.ID]])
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
        [id:'prepare',kind:'IMAGE_PREPARATION',x:490,y:10,settings:[channels:['Signal'],projection:'MAX',crop:'ANNOTATIONS',
                annotationClass:'Crop target']],
        [id:'classify',kind:'OBJECT_CLASSIFIER',x:490,y:230,settings:[classifier:'Native test classifier',resetExisting:true,
                requireMeasurements:true]],
        [id:'export',kind:'EXPORT',x:730,y:230,settings:exporter],
        [id:'export-prep',kind:'EXPORT',x:730,y:10,settings:[images:true]]],
        links:[[source:'images',target:'qc'],[source:'qc',target:'prepare'],[source:'qc',target:'classify'],
               [source:'classify',target:'export',port:'OBJECTS'],[source:'prepare',target:'export-prep']]]
    def runExtra = { String name, Map definition, List entries ->
        assert tool('workflow_save',[name:name,workflow:definition]).saved
        tool('workflow_run',[name:name,image_ids:entries*.ID])
        waitFor(name) {
            def report=tool('workflow_status',[:]); report.state != 'Running' ? report : null
        }
    }
    def extra = runExtra('check-prepare-classify-export',extraGraph,transformedInputs)
    println json.toJson(extra)
    assert extra.state == 'Finished' : extra
    def runPath = Path.of(extra.output)
    def checkReport = json.fromJson(Files.readString(runPath.resolve('qc/image-check.json')), List)
    assert checkReport*.decision == ['PASS','SKIP']
    assert checkReport*.saturatedPercent*.get('Signal') == [0.0d,100.0d]
    def prepareExport = json.fromJson(Files.readString(runPath.resolve('export-prep/summary.json')), Map)
    assert prepareExport.state == 'Finished' && prepareExport.requested == 1
    assert prepareExport.images[0].timeCalibration.timepoints == [0.0d,8.5d]
    assert prepareExport.images[0].timeCalibration.unit == 'SECONDS'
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
    def inspectSettings = { String className, String title, def sample, Map settings, String key ->
        def loader = gui.getMenu('Extensions>CI Workflow', false).items.first().onAction.class.classLoader
        def adapter = Class.forName(className, true, loader)
        def method = adapter.getMethod('configure', QuPathGUI.class, Window.class, qupath.lib.images.ImageData.class, com.google.gson.JsonObject.class)
        def pending = new FutureTask({ method.invoke(null, gui, window, sample, json.toJsonTree(settings).asJsonObject) } as Callable)
        Platform.runLater(pending)
        println "Settings: " + title
        def popup = nativeWindow(title)
        assert onFx { popup.owner == window }
        if (className.endsWith('WorkflowSegmentation')) onFx {
            popup.scene.root.applyCss()
            def tabs = popup.scene.root.lookup('.tab-pane')
            def initialTab = tabs.selectionModel.selectedItem
            tabs.tabs.each { tab ->
                tabs.selectionModel.select(tab)
                popup.scene.root.applyCss()
                popup.scene.root.layout()
                assert popup.scene.root.lookupAll('.check-box').any {
                    it.text == 'Add shape and intensity measurements' && it.selected
                } : tab.text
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
            if (cancel != null) assert Math.abs(save.height - cancel.height) < 1.5
        }
        onFx { save.fire() }
        def saved = pending.get(35, TimeUnit.SECONDS)
        assert saved?.has(key)
    }
    def exampleOne = project.imageList[2].readImageData()
    def exampleTwo = fixtureEntry.readImageData()
    try {
        inspectSettings('qupath.ext.citools.WorkflowCalibration','CI Tools · Calibration · Workflow settings',exampleTwo,
                pipeline.steps.find { it.id == 'calibrate' }.settings,'x')
        inspectSettings('qupath.ext.cidenoise.WorkflowDenoise','CI Denoise',exampleOne,config.steps[1].settings,'strength')
        inspectSettings('qupath.ext.cidl.WorkflowSegmentation','CI Deep Learning Segmentation · Prediction · Workflow settings',
                exampleOne,config.steps[2].settings,'engine')
        inspectSettings('qupath.ext.cianalysis.WorkflowAnalysis','CI Analysis · Workflow settings',exampleOne,
                config.steps.find { it.id == 'analysis' }.settings,'script')
        inspectSettings('qupath.ext.cispectralunmixing.WorkflowUnmixing','CI Spectral Unmixing',exampleTwo,
                pipeline.steps.find { it.id == 'unmix' }.settings,'method')
        inspectSettings('qupath.ext.cideconvolve.WorkflowDeconvolution','CI Deconvolve',exampleTwo,
                pipeline.steps.find { it.id == 'deconv' }.settings,'iterations')
        inspectSettings('qupath.ext.cipixel.WorkflowPixels','CI Pixel Classifier · Load classifier · Workflow settings',exampleTwo,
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
    onFx {
        def objectMenu = gui.getMenu('Extensions>CI Object Classifier', false)
        assert objectMenu.items.size() == 4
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
    onFx { window.scene.lookup('#workflow-name').text = 'Save before closing' }
    Platform.runLater {
        javafx.event.Event.fireEvent(window, new javafx.stage.WindowEvent(window, javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST))
    }
    def unsaved = nativeWindow('Unsaved workflow')
    onFx {
        def box = unsaved.scene.root
        assert box.buttonTypes*.text.toSet() == ['Save','Discard','Cancel'].toSet()
        box.lookupButton(box.buttonTypes.find { it.text == 'Save' }).fire()
    }
    waitFor('saved when closing') {
        Files.isRegularFile(projectFolder.resolve('ci-workflows/Save before closing.json')) && onFx { !window.showing }
    }
    onFx { gui.getMenu('Extensions>CI Workflow', false).items.first().fire() }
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
