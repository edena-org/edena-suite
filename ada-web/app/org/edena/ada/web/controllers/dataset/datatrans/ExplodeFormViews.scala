package org.edena.ada.web.controllers.dataset.datatrans

import org.edena.ada.server.models.datatrans.{ExplodeJsonKey, ExplodeTransformation}
import org.edena.play.controllers.WebContext
import play.api.data.Forms._
import play.api.data.format.Formatter
import views.html.{datasettrans => view}
import org.edena.core.DefaultTypes.Seq

/**
  * The create / edit form of [[ExplodeTransformation]]: the arrays and the copied fields comma-separated, the Json keys
  * a JSON array.
  */
object ExplodeFormViews extends DataSetTransformationFormViews[ExplodeTransformation] {

  private implicit val jsonKeysFormatter: Formatter[Seq[ExplodeJsonKey]] = prettyJsonFormatter[Seq[ExplodeJsonKey]]

  override protected val extraMappings =
    Seq(
      // comma-separated
      "arrayFieldNames" -> of(seqFormatter).verifying("At least one array field required.", _.nonEmpty),
      "copyFieldNames" -> default(of(seqFormatter), Nil),
      "jsonKeys" -> default(of[Seq[ExplodeJsonKey]], Nil)
    )

  override protected def viewElements(implicit webContext: WebContext) =
    idForm => view.explodeElements(idForm.id, idForm.form)
}
