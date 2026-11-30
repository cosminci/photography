export interface Step {
  readonly method: string;
  readonly args: readonly unknown[];
}

const TERMINAL = new Set(["stdout", "publish"]);

export const recorder = { steps: [] as Step[], stdout: "" };

function chain(): unknown {
  return new Proxy(() => undefined, {
    get(_target, property) {
      if (typeof property === "symbol" || property === "then") {
        return undefined;
      }
      return (...args: unknown[]) => {
        recorder.steps.push({ method: property, args });
        return TERMINAL.has(property) ? Promise.resolve(recorder.stdout) : chain();
      };
    },
  });
}

export const dag = chain();

export function object(): () => void {
  return () => undefined;
}

export const func = object;
export const argument = object;
