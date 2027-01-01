package ua.org.wikimedia.wlx.jury

import org.mockito.{ArgumentMatchersSugar, IdiomaticStubbing}
import org.scalawiki.MwBot

import scala.io.{Codec, Source}

trait JuryTestHelpers extends IdiomaticStubbing with ArgumentMatchersSugar {

  def mockBot(): MwBot = {
    val bot = mock[MwBot]
    bot.log returns MwBot.system.log
    bot.system returns MwBot.system
    bot
  }

  def resourceAsString(resource: String): String = {
    val is = getClass.getClassLoader.getResourceAsStream(resource)
    Source.fromInputStream(is)(Codec.UTF8).mkString
  }

}
