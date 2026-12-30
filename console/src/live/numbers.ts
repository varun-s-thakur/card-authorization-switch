/** One decimal under 10, whole numbers above. */
export const rounded = (value: number) => (value < 10 ? Math.round(value * 10) / 10 : Math.round(value));

export const milliseconds = (value: number) => `${rounded(value)} ms`;
