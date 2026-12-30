// jsdom has no EventSource. This one does what a test tells it: send an event, lose the connection or be refused.
export class FakeEventSource {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSED = 2;
  static made: FakeEventSource[] = [];

  readyState: number = FakeEventSource.CONNECTING;
  private readonly listeners = new Map<string, ((event: { data?: string }) => void)[]>();

  constructor(readonly url: string) {
    FakeEventSource.made.push(this);
  }

  addEventListener(type: string, listener: (event: { data?: string }) => void) {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener]);
  }

  close() {
    this.readyState = FakeEventSource.CLOSED;
  }

  /** An event with this as its data line; a text is sent as it is. */
  send(type: "history" | "snapshot", data: unknown) {
    if (this.readyState !== FakeEventSource.CLOSED) {
      this.readyState = FakeEventSource.OPEN;
      this.emit(type, { data: typeof data === "string" ? data : JSON.stringify(data) });
    }
  }

  /** The connection is lost: the browser says so and opens it again by itself. */
  lose() {
    this.readyState = FakeEventSource.CONNECTING;
    this.emit("error", {});
  }

  /** The server said no, such as with a 503: the browser gives up. */
  refuse() {
    this.readyState = FakeEventSource.CLOSED;
    this.emit("error", {});
  }

  private emit(type: string, event: { data?: string }) {
    for (const listener of this.listeners.get(type) ?? []) {
      listener(event);
    }
  }
}
