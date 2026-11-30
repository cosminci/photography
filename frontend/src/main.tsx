import { render } from "solid-js/web";
import { App } from "./app/App";
import { readAppConfig } from "./app/AppConfig";
import { makeHttpAlbumClient } from "./features/albums/api/HttpAlbumClient";
import { makeAlbumPhotoEvents } from "./features/albums/api/AlbumPhotoEvents";
import { createEditorSession } from "./features/editing/EditorSession";
import { makeHttpEditorSession } from "./features/editing/HttpEditorSession";
import { EditorSessionGate } from "./features/editing/EditorSessionGate";
import { makeEditorRequests } from "./features/editing/EditorRequests";
import { createBrowserIdentity, isBrowserReload, readBrowserIdentity } from "./features/editing/BrowserIdentity";
import { BrowserIdentityGate } from "./features/editing/BrowserIdentityGate";

const target = document.getElementById("app");
if (target === null) {
  throw new Error("The frontend entry point is missing #app.");
}

const events = makeAlbumPhotoEvents((url) => new EventSource(url));
render(
  () => (
    <BrowserIdentityGate readIdentity={() => readBrowserIdentity(indexedDB, createBrowserIdentity)}>
      {(editorId) => {
        const reloading = isBrowserReload(performance.getEntriesByType("navigation"));
        const session = createEditorSession(makeHttpEditorSession(fetch), localStorage, createBrowserIdentity, editorId, reloading);
        const client = makeHttpAlbumClient(makeEditorRequests(fetch, session));
        return (
          <EditorSessionGate session={session}>
            <App client={client} events={events} session={session} historyLimit={readAppConfig(import.meta.env).historyLimit} />
          </EditorSessionGate>
        );
      }}
    </BrowserIdentityGate>
  ),
  target,
);
