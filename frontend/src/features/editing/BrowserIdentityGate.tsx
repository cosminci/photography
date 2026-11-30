import { ErrorBoundary, Show, createResource, type JSX } from "solid-js";

export function BrowserIdentityGate(props: { readIdentity: () => Promise<string>; children: (identity: string) => JSX.Element }) {
  const [identity, { refetch: rereadIdentity }] = createResource(() => props.readIdentity());

  return (
    <ErrorBoundary
      fallback={(failure: Error, reset) => (
        <section class="session-feedback">
          <p role="alert">{failure.message}</p>
          <button
            type="button"
            onClick={() => {
              void rereadIdentity();
              reset();
            }}
          >
            Retry browser identification
          </button>
        </section>
      )}
    >
      <Show when={identity()} fallback={<p role="status">Opening browser identification…</p>}>
        {(resolvedIdentity) => props.children(resolvedIdentity())}
      </Show>
    </ErrorBoundary>
  );
}
