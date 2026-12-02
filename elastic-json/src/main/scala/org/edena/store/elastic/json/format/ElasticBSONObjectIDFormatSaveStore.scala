package org.edena.store.elastic.json.format

import scala.concurrent.Future

import com.sksamuel.elastic4s.ElasticClient
import org.edena.core.Identity
import org.edena.store.elastic.ElasticSetting
import play.api.libs.json.Format

final class ElasticBSONObjectIDFormatSaveStore[E, ID](
  indexName: String,
  val client: ElasticClient[Future],
  setting: ElasticSetting)(
  implicit val coreFormat: Format[E], identity: Identity[E, ID]
) extends ElasticFormatSaveStore[E, ID](
  indexName, setting
) with BSONObjectIDFormatElasticImpl[E, ID]