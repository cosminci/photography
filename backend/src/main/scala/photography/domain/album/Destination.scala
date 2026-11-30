package photography.domain.album

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import cats.syntax.all.*
import cats.data.NonEmptyList

type DestinationName = String :| (Not[Empty] & Not[Blank])

final case class Destination(label: ChapterLabel, countries: NonEmptyList[Country]):
  def name: DestinationName = label.displayName
  def isHome: Boolean       = label.isHome

enum ChapterLabel derives CanEqual:
  case Home
  case Vacation(name: DestinationName)

  def displayName: DestinationName = this match
    case Home           => ChapterLabel.homeName
    case Vacation(name) => name

  def isHome: Boolean = this match
    case Home        => true
    case _: Vacation => false

object ChapterLabel:
  private val homeName: DestinationName = "Home"

  def isReservedName(name: String): Boolean = name === (homeName: String)
