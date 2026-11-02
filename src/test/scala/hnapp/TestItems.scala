package hnapp

import hnapp.db.Db
import hnapp.db.ItemRepo
import hnapp.model.Comment
import hnapp.model.Story

import java.time.Instant

/** Small hand-made items, so that tests don't need data from Algolia */
object TestItems {

  val config: Config = Config(
    hostName = "",
    port = 0,
    dbPath = "unused.db",
    itemsPerPage = 2,
    maxPage = 10,
    retentionDays = 30,
    cacheTtlSeconds = 0,
    cacheMaxBytes = 0,
    searchTimeLimitMillis = 3000,
    ingestEnabled = false
  )

  /** Created at 1000 + id seconds */
  def story(id: Long, title: String, author: String = "pg", domain: String = "example.com", score: Int = 1, numComments: Int = 0): Story =
    Story(
      id = id,
      subkind = "link",
      author = Some(author),
      title = Some(title),
      body = None,
      score = Some(score),
      numComments = numComments,
      url = Some(s"https://$domain/"),
      domain = Some(domain),
      createdAt = Instant.ofEpochSecond(1000 + id),
      updatedAt = Instant.ofEpochSecond(1000 + id)
    )

  /** A reply to story 1, created at 1000 + id seconds */
  def comment(id: Long, body: String, author: String = "dang", storyTitle: String = "Story"): Comment =
    Comment(
      id = id,
      author = Some(author),
      body = Some(body),
      storyId = Some(1),
      storyTitle = Some(storyTitle),
      parentId = Some(1),
      createdAt = Instant.ofEpochSecond(1000 + id),
      updatedAt = Instant.ofEpochSecond(1000 + id)
    )

  /** Repo with a fresh database in a temp dir */
  def repo(): ItemRepo = {
    val dir = java.nio.file.Files.createTempDirectory("hnapp-test")
    val db = new Db(dir.resolve("test.db").toString, poolSize = 2)
    db.migrate()
    new ItemRepo(db)
  }
}
