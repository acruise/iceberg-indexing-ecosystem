package com.cloudera.acruise.exprsketch

import dotty.tools.dotc.Driver
import dotty.tools.dotc.reporting.StoreReporter

import java.nio.file.Files

// Runs the whole compiler on a source string and returns the error messages. munit's compileErrors stops after
// type checking, and capture checking is a later phase, so its rejections have to be observed this way.
object Compiler:
  // A forked test JVM does not list its classpath in java.class.path, so the three entries that a snippet needs
  // are found from classes known to be in them: the Scala 2 library, the Scala 3 library and this module.
  private val classpath: String =
    List(classOf[Option[?]], classOf[scala.deriving.Mirror], NullCapability.getClass)
      .map(c => java.nio.file.Paths.get(c.getProtectionDomain.nn.getCodeSource.nn.getLocation.nn.toURI).toString)
      .distinct.mkString(java.io.File.pathSeparator)

  def errors(source: String, options: String*): List[String] =
    val dir = Files.createTempDirectory("exprsketch").nn
    val file = dir.resolve("Snippet.scala").nn
    Files.writeString(file, source)
    val args = Array("-classpath", classpath, "-d", dir.toString,
      "-experimental", "-Yexplicit-nulls") ++ options :+ file.toString
    val reporter = StoreReporter()
    Driver().process(args, reporter)
    reporter.allErrors.map(_.message)
