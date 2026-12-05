import { expect, test } from "bun:test";

function output(name: string): Promise<string> {
  return Bun.file(new URL(`../dist/${name}`, import.meta.url)).text();
}

test("old directory links resolve to the single indexed apps page", async () => {
  const [directory, redirects, legacy, sitemap] = await Promise.all([
    output("apps.html"), output("_redirects"), output("showcase.html"), output("sitemap.xml"),
  ]);
  expect(redirects.split("\n")).toContain("/showcase /apps 301");
  expect(redirects.split("\n")).toContain("/showcase.html /apps 301");
  expect(legacy).toContain('href="apps.html"');
  expect(directory).toContain('<link rel="canonical" href="https://simplysync.org/apps"');
  expect(sitemap).toContain("<loc>https://simplysync.org/apps</loc>");
  expect(sitemap).not.toContain("/showcase");
});

test("new ideas are discoverable in the same repository and ranked by thumbs-up votes", async () => {
  const directory = await output("apps.html");
  const links = Array.from(directory.matchAll(/href="(https:\/\/github\.com\/[^"]+\/issues[^"]*)"/g),
    ([, href]) => new URL(href!.replaceAll("&amp;", "&")));
  const submit = links.find(url => url.pathname.endsWith("/issues/new"))!;
  const board = links.find(url => url.pathname.endsWith("/issues"))!;
  expect(submit.pathname).toBe(board.pathname + "/new");
  const prefix = submit.searchParams.get("title")!.replace(/:\s*$/, "");
  expect(prefix).toBeTruthy();
  expect(submit.searchParams.get("body")).toBeTruthy();
  const query = board.searchParams.get("q");
  expect(query).toContain(`in:title "${prefix}"`);
  expect(query).toContain("sort:reactions-+1-desc");
});
