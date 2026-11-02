package hnapp.model

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

/** A Hacker News story or comment, as displayed by hnapp */
sealed trait Item {

  def id: Long

  def author: Option[String]

  /** HTML */
  def body: Option[String]

  def createdAt: Instant

  def updatedAt: Instant

  def kind: String

  /** link, ask, show, poll, job, comment */
  def subkind: String

  def commentsUrl: String = Item.commentsUrl(id)

  def authorUrl: String = "https://news.ycombinator.com/user?id=" + URLEncoder.encode(author.getOrElse(""), StandardCharsets.UTF_8)

  /** Link URL if the item has it, or Hacker News comments link otherwise */
  def mainUrl: String
}

final case class Story(
  id: Long,
  /** link, ask, show, poll, job */
  subkind: String,
  author: Option[String],
  title: Option[String],
  body: Option[String],
  score: Option[Int],
  numComments: Int,
  /** Only http(s) URLs */
  url: Option[String],
  domain: Option[String],
  createdAt: Instant,
  updatedAt: Instant
) extends Item {

  def kind: String = "story"

  def mainUrl: String = url.getOrElse(commentsUrl)
}

final case class Comment(
  id: Long,
  author: Option[String],
  body: Option[String],
  storyId: Option[Long],
  storyTitle: Option[String],
  parentId: Option[Long],
  createdAt: Instant,
  updatedAt: Instant
) extends Item {

  def kind: String = "comment"

  def subkind: String = "comment"

  def mainUrl: String = commentsUrl

  /** The old version showed the "parent" link only if the parent is not the story */
  def parentCommentId: Option[Long] = parentId.filter(p => !storyId.contains(p))
}

object Item {

  def commentsUrl(id: Long): String = s"https://news.ycombinator.com/item?id=$id"
}
