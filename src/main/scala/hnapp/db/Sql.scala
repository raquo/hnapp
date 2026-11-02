package hnapp.db

/** SQL fragment with `?` placeholders, and values for them (String or Int) */
final case class Sql(
  text: String,
  params: List[String | Int]
)
