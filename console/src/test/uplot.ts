// jsdom draws nothing: uPlot cannot even be loaded there. This fake records what the wrapper does with it.
export class FakePlot {
  static made: FakePlot[] = [];
  data: unknown = null;
  sizes: { width: number; height: number }[] = [];
  destroyed = false;

  constructor(
    readonly options: {
      hooks: { setCursor: ((plot: { cursor: { idx: number | null } }) => void)[] };
      series: { dash?: number[] }[];
      axes: { show?: boolean; values?: (plot: unknown, splits: number[]) => string[] }[];
    },
    _data: unknown,
    readonly target: HTMLElement,
  ) {
    FakePlot.made.push(this);
  }

  setData(data: unknown) {
    this.data = data;
  }

  setSize(size: { width: number; height: number }) {
    this.sizes.push(size);
  }

  destroy() {
    this.destroyed = true;
  }
}

export class FakeResizeObserver {
  static made: FakeResizeObserver[] = [];
  observing = false;

  constructor(private readonly changed: (entries: { contentRect: { width: number } }[]) => void) {
    FakeResizeObserver.made.push(this);
  }

  observe() {
    this.observing = true;
  }

  disconnect() {
    this.observing = false;
  }

  resize(width: number) {
    this.changed([{ contentRect: { width } }]);
  }
}
