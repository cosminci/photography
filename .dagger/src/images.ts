const PIN = /^FROM (\S+:\S+@sha256:[0-9a-f]{64}) AS ([a-z]+)$/;

export function parseImagePins(dockerfile: string): ReadonlyMap<string, string> {
  const pins = new Map<string, string>();
  for (const line of dockerfile
    .split("\n")
    .filter((dockerfileLine) => dockerfileLine.trim() !== "")) {
    const match = PIN.exec(line);
    if (match?.[1] === undefined || match[2] === undefined) {
      throw new Error(`image pin must be "FROM <image>:<tag>@sha256:<digest> AS <name>": ${line}`);
    }
    if (pins.has(match[2])) {
      throw new Error(`duplicate image pin: ${match[2]}`);
    }
    pins.set(match[2], match[1]);
  }
  return pins;
}

export function requireImagePin(pins: ReadonlyMap<string, string>, name: string): string {
  const image = pins.get(name);
  if (image === undefined) {
    throw new Error(`missing image pin: ${name}`);
  }
  return image;
}
