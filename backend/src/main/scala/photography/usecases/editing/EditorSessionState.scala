package photography.usecases.editing

import photography.domain.editing.EditingLock
import photography.domain.editing.EditorId
import photography.domain.editing.EditorSession

final case class EditorSessionState(sessions: Map[EditorId, EditorSession], locks: Set[EditingLock])
