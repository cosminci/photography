package photography.domain.editing

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import photography.domain.album.AlbumId
import photography.domain.layout.SpreadId

import java.util.UUID
import scala.concurrent.duration.FiniteDuration

opaque type EditorId = UUID
object EditorId:
  def apply(value: UUID): EditorId         = value
  extension (id: EditorId) def value: UUID = id

opaque type SessionId = UUID
object SessionId:
  def apply(value: UUID): SessionId         = value
  extension (id: SessionId) def value: UUID = id

type LeaseSeconds          = Long :| Positive
type EditorAliasConstraint = Not[Blank]
type EditorAlias           = String :| EditorAliasConstraint

opaque type TabId = UUID
object TabId:
  def apply(value: UUID): TabId         = value
  extension (id: TabId) def value: UUID = id

opaque type ConnectionGeneration = UUID
object ConnectionGeneration:
  def apply(value: UUID): ConnectionGeneration                 = value
  extension (generation: ConnectionGeneration) def value: UUID = generation

final case class EditorConnection(session: SessionId, tab: TabId, generation: ConnectionGeneration)

opaque type TargetRevision = BigInt
object TargetRevision:
  val initial: TargetRevision                     = BigInt(0)
  def from(value: BigInt): Option[TargetRevision] = Option.when(value >= 0)(value)
  extension (revision: TargetRevision)
    def next: TargetRevision = revision + 1
    def value: BigInt        = revision

opaque type GrantId = UUID
object GrantId:
  def apply(value: UUID): GrantId            = value
  extension (grant: GrantId) def value: UUID = grant

final case class Editor(id: EditorId, alias: EditorAlias)
final case class SessionLease(lastHeartbeat: FiniteDuration, expiresAt: FiniteDuration)

final case class EditorSession(
    id: SessionId,
    editor: Editor,
    lease: SessionLease,
    maybeConnection: Option[EditorConnection],
    targetRevision: TargetRevision
)

enum EditingTarget:
  case Spread(id: SpreadId)
  case Cover(album: AlbumId)

final case class EditingLock(target: EditingTarget, session: SessionId, grant: GrantId, expiresAt: FiniteDuration)
