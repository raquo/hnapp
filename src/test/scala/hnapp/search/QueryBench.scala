package hnapp.search

import hnapp.db.Db
import hnapp.db.ItemRepo

import java.io.PrintWriter
import scala.io.Source
import scala.util.Using

/** Dev tool: runs real queries against a database, slowest first, with SQLite's query plans.
  * Optionally writes the ids found for each query, to compare the results before and after a change.
  *
  * Input: a TSV with the request count, subscriber count and query in columns 1, 2 and 6 (see notes/todo.md).
  *
  * {{{
  * HNAPP_DB_PATH=… sbt "Test/runMain hnapp.search.QueryBench top300.tsv [page] [showPlansSlowerThanMs] [idsOutFile]"
  * }}}
  */
object QueryBench {

  final case class Row(reqs: Long, subs: Long, query: String, ms: Double, ids: List[Long], hasMore: Boolean, plans: List[String])

  def main(args: Array[String]): Unit = {
    val path = args(0)
    val page = args.lift(1).fold(1)(_.toInt)
    val showPlansOverMs = args.lift(2).fold(50.0)(_.toDouble)
    val idsOut = args.lift(3)
    val perPage = 30
    val db = new Db(sys.env("HNAPP_DB_PATH"), poolSize = 1)
    val repo = new ItemRepo(db)

    val queries = Using.resource(Source.fromFile(path)) { src =>
      src.getLines().map(_.split('\t')).collect {
        case cols if cols.length >= 6 && cols(0).trim.forall(_.isDigit) && cols(0).trim.nonEmpty =>
          (cols(0).trim.toLong, cols(1).trim.toLong, cols(5))
      }.toList
    }

    val results = queries.map { (reqs, subs, text) =>
      val query = Query.parse(text)
      val need = page * perPage + 1
      val sqls = List(ItemRepo.Stories, ItemRepo.Comments).flatMap(SqlBuilder.idsQueries(_, query))
      val start = System.nanoTime()
      val ids = sqls.flatMap(repo.searchIds(_, need)).distinct.sorted(using Ordering[Long].reverse)
      val ms = (System.nanoTime() - start) / 1e6
      val plans = sqls.map { sql =>
        db.withConnection { conn =>
          Using.resource(conn.prepareStatement("EXPLAIN QUERY PLAN " + sql.text)) { st =>
            (sql.params :+ need).zipWithIndex.foreach {
              case (s: String, i) => st.setString(i + 1, s)
              case (n: Int, i) => st.setInt(i + 1, n)
            }
            Using.resource(st.executeQuery()) { rs =>
              val lines = List.newBuilder[String]
              while (rs.next()) lines += rs.getString(4)
              s"${sql.text}\n    ${lines.result().mkString("\n    ")}"
            }
          }
        }
      }
      Row(reqs, subs, text, ms, ids.slice((page - 1) * perPage, page * perPage), ids.size >= need, plans)
    }

    val sorted = results.sortBy(-_.ms)
    println(f"${"ms"}%9s ${"ids"}%4s ${"reqs"}%8s ${"subs"}%5s  query")
    sorted.take(40).foreach(r => println(f"${r.ms}%9.2f ${r.ids.size}%4d ${r.reqs}%8d ${r.subs}%5d  ${r.query}"))
    val times = results.map(_.ms).sorted
    def pct(p: Double) = times((p * (times.size - 1)).round.toInt)
    println(f"\n${times.size} queries, page $page: p50 ${pct(0.5)}%.1f ms, p90 ${pct(0.9)}%.1f ms, p99 ${pct(0.99)}%.1f ms, max ${times.last}%.1f ms, total ${times.sum}%.0f ms")
    sorted.filter(_.ms > showPlansOverMs).foreach { r =>
      println(s"\n===== ${r.query}  (${r.ms} ms)\n${r.plans.mkString("\n")}")
    }
    idsOut.foreach { file =>
      Using.resource(new PrintWriter(file)) { out =>
        results.foreach(r => out.println(s"${r.query}\t${r.ids.mkString(",")}\t${r.hasMore}"))
      }
    }
  }
}
