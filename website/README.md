# Website

The public site for a company that runs the platform. It ships as DIFME; put your own name on it by changing one file.
Plain HTML, CSS and a little script: no framework, no packages, no cookies, nothing loaded from other sites.

## Make it yours

1. Put your logo (`.svg`, `.png` or `.webp`, readable on a light background) in `assets/`.
2. Edit `brand.json`, or keep your own copy elsewhere and pass its path to the build:

| Field | What it is |
|---|---|
| `company`, `tagline`, `product`, `growProduct`, `agent` | Names used across the site: `product` is the shopping app, `growProduct` the money app |
| `logo` | File name in `assets/` |
| `siteUrl` | Your address, for canonical links and the sitemap; empty leaves them out |
| `colors` | `ink` (text), `primary` (buttons), `accent`, `paper` (background), as `#rrggbb` |
| `links.app` | Where "Try" goes; empty points to the savings example |
| `links.source`, `links.social` | Source code; a list of `{ "name", "url" }` |
| `preview` | The banner. Leave it on until you can take real orders; empty removes it |
| `legal` | Your legal entity, address, email, grievance officer, terms and privacy links |

3. Change the words in `content/` if yours differ: `services.json` (each solution: what it finds, checks and who carries it
   out, and `where` it is offered: `app`, `grow` or `exchange`) and `faq.json`. `{{agent}}`, `{{product}}`, `{{growProduct}}` and `{{company}}` are filled in.
4. Build with Node 22 and publish the folder on any web host:

```bash
node website/build.mjs                       # writes website/dist
node website/build.mjs my-brand.json out/    # another brand, another folder
```

The build stops when a colour pair is hard to read (below 4.5:1), a link is not `https:` or `mailto:`, or a name is missing.
Until `legal` is filled in, the legal page says that the terms and the grievance officer are not published.

The savings example uses the app's own rule (`edge/app/src/offermate/money.ts`); `test.mjs` fails if they differ.

The font is Hanken Grotesk (SIL Open Font License 1.1, `assets/hanken-grotesk-LICENSE.txt`). Decision: ADR-044.
