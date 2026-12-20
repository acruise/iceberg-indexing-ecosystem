// Bare settings apply to every subproject under sbt 2.
scalaVersion := "2.13.18"
organization := "com.cloudera.acruise"
version := "0.1.0-SNAPSHOT"
scalacOptions ++= Seq("-deprecation", "-feature", "-Xlint", "-release:21")
javacOptions ++= Seq("--release", "21", "-Xlint:all")
Compile / doc / javacOptions --= Seq("-Xlint:all") // javadoc rejects it
Test / fork := true
libraryDependencies ++= Seq(
  "org.scalameta" %% "munit" % "1.2.3" % Test,
  "com.github.sbt.junit" % "jupiter-interface" % JupiterKeys.jupiterVersion.value % Test,
  "org.junit.jupiter" % "junit-jupiter-params" % "6.0.3" % Test,
  "org.assertj" % "assertj-core" % "3.27.7" % Test
)

// The proposed service-provider interface and the build-configuration machinery
// (com.cloudera.iceberg.proposed.puffin). Pure Java; downstream code depends on this.
lazy val puffinSpi = project
  .in(file("puffin-spi"))
  .settings(
    name := "iceberg-indexing-puffin-spi",
    crossPaths := false, // a Java library, so no Scala-version suffix on the artifact
    autoScalaLibrary := false,
    libraryDependencies += "org.apache.iceberg" % "iceberg-core" % "1.12.0"
  )

// Reference blob types built against the SPI: the f16 presence filter and the n-gram Bloom filter.
lazy val blobTypes = project
  .in(file("blob-types"))
  .dependsOn(puffinSpi)
  .settings(
    name := "iceberg-indexing-blob-types",
    libraryDependencies += "com.ibm.icu" % "icu4j" % "78.3"
  )

// The progressive-indexing simulator. Not published.
lazy val simulator = project
  .in(file("simulator"))
  .dependsOn(blobTypes)
  .settings(
    name := "progressive-indexing-simulator",
    publish / skip := true,
    // Simulations hold a whole table in memory; keep them out of sbt's own heap.
    Test / javaOptions += "-Xmx2g",
    run / fork := true,
    run / javaOptions += "-Xmx16g" // seed sweeps run many simulations at once
  )

// Enumerates small commit histories and classifies each retry by what the specification's retry conditions say,
// against a ground truth of serial equivalence. Not published.
lazy val commitHistories = project
  .in(file("commit-histories"))
  .settings(
    name := "commit-histories",
    publish / skip := true,
    run / fork := true
  )

// The Scala 3 listings of docs/proposals/stored-expressions-paper.tex, kept compiling: requirements as context
// parameters, and the ZIO and cats-effect encodings. Depends on no other module here. Not published.
lazy val expressionSketch = project
  .in(file("expression-sketch"))
  .settings(
    name := "expression-sketch",
    scalaVersion := "3.7.3",
    // -Xlint is a Scala 2 option. Under -Yexplicit-nulls a reference type excludes null, so "A | Null" marks the
    // null effect (NullEffect.scala). -experimental admits the capture checking import of NullCapability.scala.
    scalacOptions := Seq("-deprecation", "-feature", "-release:21", "-Yexplicit-nulls", "-experimental"),
    publish / skip := true,
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio" % "2.1.21",
      "org.typelevel" %% "cats-effect" % "3.6.3",
      "org.typelevel" %% "cats-mtl" % "1.5.0",
      // NullCapabilitySuite runs the whole compiler, since capture checking follows the phase that munit observes.
      "org.scala-lang" %% "scala3-compiler" % scalaVersion.value % Test
    )
  )

lazy val root = rootProject
  .aggregate(puffinSpi, blobTypes, simulator, commitHistories, expressionSketch)
  .settings(
    name := "progressive-indexing",
    publish / skip := true
  )
