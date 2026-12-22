// Kotlin's `kotlin.random.Random(seed)` (XorWow), so synthetic fixtures match the Kotlin screenshot fixtures exactly.
export class KotlinRandom {
  private x: number;
  private y: number;
  private z = 0;
  private w = 0;
  private v: number;
  private addend: number;

  constructor(seed: number) {
    const seed1 = seed | 0;
    const seed2 = seed1 >> 31;
    this.x = seed1;
    this.y = seed2;
    this.v = ~seed1;
    this.addend = (seed1 << 10) ^ (seed2 >>> 4);
    for (let i = 0; i < 64; i++) this.nextInt();
  }

  nextInt(): number {
    let t = this.x;
    t ^= t >>> 2;
    this.x = this.y;
    this.y = this.z;
    this.z = this.w;
    const v0 = this.v;
    this.w = v0;
    t = (t ^ (t << 1)) ^ v0 ^ (v0 << 4);
    this.v = t;
    this.addend = (this.addend + 362437) | 0;
    return (t + this.addend) | 0;
  }

  private nextBits(count: number) {
    return (this.nextInt() >>> (32 - count)) & (-count >> 31);
  }

  nextIntBelow(until: number): number {
    if ((until & -until) === until) return this.nextBits(31 - Math.clz32(until));
    for (;;) {
      const bits = this.nextInt() >>> 1;
      const value = bits % until;
      if (((bits - value + (until - 1)) | 0) >= 0) return value;
    }
  }

  nextDouble(until = 1): number {
    const high = this.nextBits(26);
    const low = this.nextBits(27);
    const r = (high * 2 ** 27 + low) / 2 ** 53;
    return r * until;
  }
}
