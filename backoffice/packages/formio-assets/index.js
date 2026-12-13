// Points the Form.io renderer at the copies made by copy.mjs (served from the app's own public/formio-cdn), so no form
// or builder loads anything from Form.io's CDN. Call it before Formio.builder / Formio.createForm.
// By default the base is the bundle's public path (`/remotes/<app>/` when deployed, the dev server's root locally).
/* global __webpack_public_path__ */
export function serveFormioAssetsLocally(Formio, base = `${__webpack_public_path__}formio-cdn`) {
  Formio.cdn.setBaseUrl(base.replace(/\/+$/, ""));
}
