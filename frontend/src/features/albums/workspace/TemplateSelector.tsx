import { For, Index, Show, createEffect, createMemo, createResource, createSignal } from "solid-js";
import type { AlbumClient } from "../model/Album";
import type { SpreadContext, SpreadTemplate } from "../model/Workspace";
import { describeFailure } from "../model/Presentation";
import { SpreadThumbnail } from "./ChapterOutline";

export function TemplateSelector(props: {
  context: SpreadContext;
  appliedTemplateId: string;
  load: AlbumClient["readTemplates"];
  unavailable: string | undefined;
  onChange: (templateId: string, opener: HTMLButtonElement) => void;
}) {
  const [catalog, { refetch: rereadTemplates }] = createResource(
    () => props.context,
    (context) => props.load(context),
  );
  const [category, setCategory] = createSignal<number>();
  const templates = createMemo(() => (catalog.state === "ready" ? catalog() : []));
  const error = createMemo(() => (catalog.state === "errored" ? describeFailure(catalog.error) : undefined));
  const loading = createMemo(() => catalog.loading);
  const categories = createMemo(() =>
    [...new Set(templates().map(categorizeTemplate))].sort((leftCategory, rightCategory) => leftCategory - rightCategory),
  );
  const unavailable = createMemo(() => props.unavailable ?? (loading() ? "Loading templates. Please wait." : undefined));
  createEffect(() => {
    const applied = templates().find((template) => template.id === props.appliedTemplateId);
    setCategory(applied === undefined ? categories()[0] : categorizeTemplate(applied));
  });
  return (
    <section class="template-selector" aria-label="Spread template selector" aria-busy={loading()}>
      <h2>Spread template selector</h2>
      <Show when={error()}>
        {(message) => (
          <p role="alert">
            {message()}{" "}
            <button type="button" onClick={() => void rereadTemplates()}>
              Retry templates
            </button>
          </p>
        )}
      </Show>
      <div class="template-counts" role="group" aria-label="Photo slot count">
        <span>Photo slot count</span>
        <Index each={categories()}>
          {(count) => (
            <button type="button" aria-pressed={category() === count()} onClick={() => setCategory(count())}>
              {count() === 10 ? "10+" : count()}
            </button>
          )}
        </Index>
      </div>
      <div class="template-strip" role="group" aria-label="Templates">
        <For each={templates().filter((template) => categorizeTemplate(template) === category())}>
          {(template) => (
            <button
              type="button"
              class="template-option"
              aria-label={template.name}
              title={unavailable() ?? template.name}
              aria-pressed={props.appliedTemplateId === template.id}
              disabled={unavailable() !== undefined}
              aria-describedby={unavailable() === undefined ? undefined : "template-unavailable"}
              onClick={(event) => {
                props.onChange(template.id, event.currentTarget);
              }}
            >
              <SpreadThumbnail slots={template.slots} />
            </button>
          )}
        </For>
      </div>
      <Show when={unavailable()}>
        {(reason) => (
          <p id="template-unavailable" class="visually-hidden">
            {reason()}
          </p>
        )}
      </Show>
    </section>
  );
}

export function categorizeTemplate(template: Pick<SpreadTemplate, "slots">): number {
  return Math.min(10, template.slots.filter((slot) => slot.kind === "photo").length);
}
