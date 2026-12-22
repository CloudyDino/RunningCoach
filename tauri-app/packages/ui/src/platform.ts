export interface Capabilities {
  shortcuts: boolean;
  offersRemember: boolean;
  updatedStamp: boolean;
}

export interface PlatformChrome {
  capabilities: Capabilities;
  note?: string;
  links: { label: string; href: string }[];
  keyHelp: string;
  connectingHelp: string;
}

export const desktopChrome: PlatformChrome = {
  capabilities: { shortcuts: true, offersRemember: false, updatedStamp: false },
  links: [],
  keyHelp: "Find your API key in Settings on intervals.icu.",
  connectingHelp: "Complete sign-in in your browser.",
};

export const webChrome: PlatformChrome = {
  capabilities: { shortcuts: false, offersRemember: true, updatedStamp: true },
  note: "For everyday use, the desktop app is recommended.",
  links: [
    { label: "Download desktop app", href: "https://github.com/CloudyDino/RunningCoach/releases" },
    { label: "Privacy", href: "https://cloudydino.github.io/RunningCoach/privacy.html" },
  ],
  keyHelp: "Your key is kept in this tab unless you choose to remember it.",
  connectingHelp: "Complete sign-in on intervals.icu.",
};
