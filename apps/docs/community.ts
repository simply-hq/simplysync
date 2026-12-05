export function renderCommunity(repoUrl: string): string {
  const ideas = new URL(repoUrl.replace(/\/$/, "") + "/issues");
  const suggest = new URL(ideas.href + "/new");
  suggest.searchParams.set("title", "App idea: ");
  suggest.searchParams.set("body", [
    '<!-- Add your app name after "App idea: " in the title so others can find it and vote. -->',
    "What would you use this app for?",
    "",
    "What should the first version let you do?",
  ].join("\n"));
  ideas.searchParams.set("q", 'is:issue is:open in:title "App idea" sort:reactions-+1-desc');

  return `<section class="apps-community" id="ideas" aria-labelledby="ideas-title">
    <h2 id="ideas-title">What should we build next?</h2>
    <p>Tell us what you’d like to do and how you do it today. Your votes help us choose a personal app we can build and keep free.</p>
    <div class="landing-actions">
      <a class="landing-primary" href="${suggest.href.replaceAll("&", "&amp;")}">Suggest an app</a>
      <a class="landing-secondary" href="${ideas.href}">Browse and vote</a>
    </div>
    <p>Anyone can browse. Sign in to GitHub to suggest an app or give the opening post a thumbs-up to vote.</p>
  </section>`;
}
