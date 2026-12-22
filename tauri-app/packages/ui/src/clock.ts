import { getContext, setContext } from "svelte";
import type { Day } from "./dates";

const KEY = Symbol("today");
/** Gives components the athlete's today from the session (Kotlin AthleteClock), read when they need it. */
export const provideToday = (read: () => Day) => setContext(KEY, read);
export const useToday = () => getContext<() => Day>(KEY);
