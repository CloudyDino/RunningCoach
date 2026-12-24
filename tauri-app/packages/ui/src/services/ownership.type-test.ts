import { ownerMembers, ownership } from "./ownership";
import type { Services } from "./types";

type Assert<T extends true> = T;
type IsNever<T> = [T] extends [never] ? true : false;
type Member = keyof Services;
type ListedMember = { [Owner in keyof typeof ownerMembers]: (typeof ownerMembers)[Owner][number] }[keyof typeof ownerMembers];
type Missing = Exclude<Member, ListedMember>;
type Unknown = Exclude<ListedMember, Member>;
type ListedOwner<MemberName extends Member> = {
  [Owner in keyof typeof ownerMembers]:
    MemberName extends (typeof ownerMembers)[Owner][number] ? Owner : never
}[keyof typeof ownerMembers];

type AllOwnedOnce = Assert<IsNever<Missing | Unknown>>;
type OwnerMapAgrees = Assert<{
  [MemberName in Member]:
    [(typeof ownership)[MemberName]] extends [ListedOwner<MemberName>]
      ? [ListedOwner<MemberName>] extends [(typeof ownership)[MemberName]]
        ? true
        : false
      : false
}[Member] extends false ? false : true>;

declare const allOwnedOnce: AllOwnedOnce;
declare const ownerMapAgrees: OwnerMapAgrees;
void allOwnedOnce;
void ownerMapAgrees;
