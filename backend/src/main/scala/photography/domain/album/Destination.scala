package photography.domain.album

import cats.data.NonEmptyList
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*

type DestinationName = String :| (Not[Empty] & Not[Blank])

final case class Destination(name: DestinationName, countries: NonEmptyList[Country]):
  def isHome: Boolean = (name: String) === "Home"
