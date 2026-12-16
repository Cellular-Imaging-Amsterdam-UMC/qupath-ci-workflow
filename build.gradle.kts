plugins { java }
group = "nl.amsterdamumc"
version = "0.1.35"
java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }
repositories { mavenCentral(); maven("https://maven.scijava.org/content/repositories/releases") }
dependencies {
    val local = providers.gradleProperty("qupathAppDir")
    if (local.isPresent) compileOnly(fileTree(local.get()) { include("*.jar") })
    else {
        compileOnly("io.github.qupath:qupath-core-processing:0.7.0")
        compileOnly("io.github.qupath:qupath-gui-fx:0.7.0")
        compileOnly("io.github.qupath:qupath-extension-bioformats:0.7.0")
        compileOnly("com.google.code.gson:gson:2.13.2")
        compileOnly("net.java.dev.jna:jna:5.17.0")
        compileOnly("org.slf4j:slf4j-api:2.0.17")
        compileOnly("org.openjfx:javafx-web:25.0.2:linux")
        for (module in listOf("base", "graphics", "controls"))
            compileOnly("org.openjfx:javafx-$module:25.0.2:linux")
    }
}
tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.jar { manifest.attributes("Implementation-Version" to project.version); from("LICENSE") { into("META-INF") } }
tasks.processResources { from("tools/compact_ngff.py") { into("qupath/ext/ciworkflow") } }

tasks.processResources { from("web/dist") { into("qupath/ext/ciworkflow/graph") }; doFirst { require(file("web/dist/index.html").isFile) { "Run pnpm build in web first" } } }
