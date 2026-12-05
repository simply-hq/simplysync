# Docs

A tiny, dependency-light static docs site for the local-first library. It
renders the shared markdown in [`docs/local-first/`](../../docs/local-first/)
into themed static HTML — those `.md` files stay the single source of truth, so
edit them, not the output.

## Commands

```sh
bun run docs:dev   # (from repo root) build, then preview on http://localhost:4200
```

From this directory you can also run `bun run build`, `bun run serve`, or
`bun run dev` directly.

Run `bunx turbo run test --filter=@simplysync/docs` from the repository root to
build the site and check the directory redirects and community links.

## How it works

`build.ts` reads each page in `docs/local-first/`, renders it with `marked`
(GFM), adds heading anchors + an on-this-page table of contents, rewrites links
(inter-doc links → `.html`, cross-repo links → GitHub blob URLs), and wraps the
result in the shared light/dark theme (`styles.css`). The builder also emits the
homepage, the personal apps directory at `/apps`, and the interactive
**Demo** SPA (source in `../todolist/web/`) with Bun's bundler. Output lands in
`dist/` as plain static files plus a `404.html`. Old `/showcase` and
`/showcase.html` links redirect to the apps directory. Edit product entries in `personal-apps.ts` and
the GitHub idea and voting links in `community.ts`.

## Adding a page

1. Add the markdown file to `docs/local-first/`.
2. Add an entry to the `pages` array in `build.ts` (`src`, `out`, `nav`).
3. Rebuild.

## Production publishing

The Publish documentation workflow builds the site on pushes to `main` in
`simplysync/simplysync`. GitHub Pages and the Cloudflare Pages project
`simplysync-docs` receive the same build. The Cloudflare job uses
`CLOUDFLARE_ACCOUNT_ID` and `CLOUDFLARE_API_TOKEN` from the
`cloudflare-pages` GitHub environment. The API token requires Account →
Cloudflare Pages → Edit for the account that owns the project.
