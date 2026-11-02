addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")

// Available in build.sbt. Not the sbt-buildkit 0.2.0 plugin: it's built with Scala 3.9, which sbt 2.0.12 can't read
libraryDependencies += "com.raquo" %% "buildkit" % "0.1.0"
