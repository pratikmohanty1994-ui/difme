/** Serves Form.io's runtime libraries from the app's own `formio-cdn` folder. Call before creating a form or builder. */
export function serveFormioAssetsLocally(Formio: { cdn: { setBaseUrl(url: string): void } }, base?: string): void;
