import { once } from "node:events";
import { createServer, type RequestListener } from "node:http";
import { URL } from "node:url";

export async function withLoopbackHttp<T>(respond: RequestListener, testRequests: (fetchResource: typeof fetch) => Promise<T>): Promise<T> {
  const server = createServer(respond);
  server.listen(0, "127.0.0.1");

  try {
    await once(server, "listening");
    const address = server.address();
    if (address === null || typeof address === "string") throw new Error("The HTTP fixture did not open an IP socket.");
    const origin = `http://127.0.0.1:${address.port.toString()}`;
    return await testRequests((path, options) => {
      if (typeof path !== "string") throw new Error("The adapter did not supply a relative request path.");
      return fetch(new URL(path, origin), options);
    });
  } finally {
    if (server.listening) {
      server.close();
      await once(server, "close");
    }
  }
}
