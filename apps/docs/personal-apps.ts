interface PersonalApp {
  name: string;
  icon: string;
  availability: string;
  description: string;
  link?: { label: string; href: string };
}

const apps: PersonalApp[] = [
  {
    name: "Simply Finance",
    icon: "finance",
    availability: "Free on iPhone, iPad and Android",
    description: "Record your spending and see what’s left in each budget, even when you’re offline.",
    link: { label: "Get Simply Finance", href: "https://simplyfinance.app/" },
  },
  {
    name: "Goalist",
    icon: "goalist",
    availability: "Free, installable web app (PWA)",
    description: "Choose one goal, break it into small actions, and see what to do today.",
    link: { label: "Open Goalist", href: "https://web.goalist.app/" },
  },
  {
    name: "Simply Notes",
    icon: "notes",
    availability: "Free public beta for iPhone and iPad",
    description: "Capture a thought offline and find it again with search. Turn on encrypted sync to carry your notes between devices.",
    link: { label: "Join the TestFlight beta", href: "https://testflight.apple.com/join/rRrgnB56" },
  },
  {
    name: "Simply Mail",
    icon: "mail",
    availability: "In development for iOS and macOS",
    description: "A unified inbox for Gmail, Outlook, and mailboxes you host with Agentic Inbox.",
  },
];

export function renderPersonalApps(): string {
  const entries = apps.map(({ name, icon, availability, description, link }) => `
      <article class="apps-entry">
        <img class="apps-icon" src="app-icons/${icon}.webp" width="64" height="64" alt="" />
        <header class="apps-name">
          <h2>${name}</h2>
          <p>${availability}</p>
        </header>
        <p class="apps-description">${description}</p>
        ${link ? `<a class="apps-link" href="${link.href}">${link.label} <span aria-hidden="true">↗</span></a>` : ""}
      </article>`).join("");

  return `<header class="apps-intro">
      <h1>Personal apps</h1>
      <div>
        <p>We’re building free apps for the things you do every day. We plan to publish the source for each one so you can make it your own.</p>
        <a href="#ideas">Help choose the next app <span aria-hidden="true">↓</span></a>
      </div>
    </header>
    <section class="apps-list" aria-label="App directory">${entries}
    </section>`;
}
