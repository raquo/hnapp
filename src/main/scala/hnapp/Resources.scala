package hnapp

import java.nio.charset.StandardCharsets
import scala.util.Using

/** Files from src/main/resources */
object Resources {

  def bytes(path: String): Option[Array[Byte]] =
    Option(getClass.getClassLoader.getResourceAsStream(path)).map(Using.resource(_)(_.readAllBytes()))

  def text(path: String): String = {
    val content = bytes(path).getOrElse(throw new IllegalStateException(s"Missing resource: $path"))
    new String(content, StandardCharsets.UTF_8)
  }
}
