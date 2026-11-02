import com.raquo.buildkit.SourceDownloader

ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "com.raquo"

val borerVersion = "1.19.0"
val jettyVersion = "12.1.14"

lazy val root = (project in file("."))
  .settings(
    name := "hnapp",
    libraryDependencies ++= Seq(
      "com.lihaoyi" %% "scalatags" % "0.13.1",
      "io.bullet" %% "borer-core" % borerVersion,
      "io.bullet" %% "borer-derivation" % borerVersion,
      "org.xerial" % "sqlite-jdbc" % "3.53.4.0",
      "org.jsoup" % "jsoup" % "1.23.2",
      "org.eclipse.jetty" % "jetty-server" % jettyVersion,
      // Jetty logs with slf4j, this prints its messages to stderr
      "org.eclipse.jetty" % "jetty-slf4j-impl" % jettyVersion,
      "org.scalameta" %% "munit" % "1.3.6" % Test
    ),
    scalacOptions ++= Seq("-deprecation", "-feature", "-Wunused:all"),
    Compile / mainClass := Some("hnapp.Main"),
    run / fork := true,
    run / connectInput := true,
    assembly / assemblyJarName := "hnapp.jar",
    // sqlite-jdbc's GraalVM feature class is in META-INF/versions/9/
    assembly / packageOptions += Package.ManifestAttributes("Multi-Release" -> "true"),
    assembly / assemblyMergeStrategy := {
      case PathList("META-INF", "MANIFEST.MF") => MergeStrategy.discard
      case PathList("META-INF", "versions", _*) => MergeStrategy.first
      case PathList("META-INF", _*) => MergeStrategy.first
      case "module-info.class" => MergeStrategy.discard
      case x => (assembly / assemblyMergeStrategy).value(x)
    }
  )

// -- Scalafmt

// Downloads the shared scalafmt config that .scalafmt.conf includes
lazy val preload = taskKey[Unit]("downloads build config files")
preload := {
  val projectDir = (ThisBuild / baseDirectory).value
  SourceDownloader.downloadVersionedFile(
    name = "scalafmt-shared-conf",
    version = "v0.1.0",
    urlPattern = version => s"https://raw.githubusercontent.com/raquo/scalafmt-config/refs/tags/$version/.scalafmt.shared.conf",
    versionFile = projectDir / ".downloads" / ".scalafmt.shared.conf.version",
    outputFile = projectDir / ".downloads" / ".scalafmt.shared.conf",
    processOutput = "#\n# DO NOT EDIT. See SourceDownloader in build.sbt\n" + _
  )
}
Global / onLoad := {
  (Global / onLoad).value andThen { state => preload.key.label :: state }
}
