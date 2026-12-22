import type { Units } from "./services/types";

export const unitLabel = (units: Units) => units === "Miles" ? "mi" : "km";
export const distanceIn = (miles: number, units: Units) => units === "Miles" ? miles : miles * 1.609344;
export const inMiles = (distance: number, units: Units) => units === "Miles" ? distance : distance / 1.609344;
export const distance = (miles: number, units: Units) => `${distanceIn(miles, units).toFixed(1)} ${unitLabel(units)}`;
export function duration(minutes: number) {
  const seconds = Math.round(minutes * 60);
  const hours = Math.floor(seconds / 3600);
  const mins = Math.floor(seconds % 3600 / 60);
  const sec = `${seconds % 60}`.padStart(2, "0");
  return hours ? `${hours}:${`${mins}`.padStart(2, "0")}:${sec}` : `${mins}:${sec}`;
}
/** A sec/mi pace as `m:ss` in [units], without the label. */
export const paceValue = (secPerMi: number, units: Units) => duration(Math.round(units === "Miles" ? secPerMi : secPerMi / 1.609344) / 60);
/** A pace band as `m:ss–m:ss /mi`, or one pace when both ends show the same, as Kotlin's paceRange. */
export function paceRange([fast, slow]: [number, number], units: Units) {
  const a = paceValue(fast, units), b = paceValue(slow, units);
  return `${a === b ? a : `${a}–${b}`} /${unitLabel(units)}`;
}
