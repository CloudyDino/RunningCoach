// OAuth settings for the web demo. OAuth sign-in stays disabled while clientId is empty.
// Once intervals.icu approves the OAuth app (flagged as a public client, with redirectUri below registered
// exactly), paste its client_id here. Never put a client_secret in this file: the site is public.
window.RUNNINGCOACH_CONFIG = {
  clientId: "",
  redirectUri: "https://cloudydino.github.io/RunningCoach/",
  scope: "ACTIVITY:READ,WELLNESS:READ,CALENDAR:READ,SETTINGS:READ",
};
