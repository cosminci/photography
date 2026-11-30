export function dispatchNativeLinkClick(link: HTMLElement, modifiers: MouseEventInit): boolean | undefined {
  let wasPrevented: boolean | undefined;
  const preventBrowserNavigation = (click: MouseEvent) => {
    wasPrevented = click.defaultPrevented;
    click.preventDefault();
  };
  window.addEventListener("click", preventBrowserNavigation, { once: true });
  try {
    link.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, ...modifiers }));
  } finally {
    window.removeEventListener("click", preventBrowserNavigation);
  }
  return wasPrevented;
}
