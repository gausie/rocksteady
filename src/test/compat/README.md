# Offline compatibility fixtures

To run these tests, use `./gradlew compatibility` or `./gradlew check`.

The Java test loads three CommonJS packages through the public `requireMain` API. The TypeScript view (`view.mts`) imports the ESM files directly. The order calculator (`order.ts`) tests type erasure, array methods and JSON. Only the tests use these fixtures. They add no Test262 variants.

Each directory with a version in its name contains an entry file and a license from the related npm tarball. These files are not changed. All of these packages have the MIT license. To get a tarball, use `npm pack --ignore-scripts name@version`. The clsx entry file comes from `dist/clsx.mjs`.

| Package | Tarball SHA-256 |
| --- | --- |
| clsx-2.1.1 | `6320104b491ca645120e8f99589ce663ff1fb337ba80066719a011bd95320303` |
| escape-string-regexp-4.0.0 | `4b44a14da6987a3c0585c2ff16b3800425732ff35cad710c65e72d7f8e33b11b` |
| fast-deep-equal-3.1.3 | `b019a0980f27638dc3f85836b0e478f188e00d7a6e5852c0819fa86f56e47b8f` |
| just-clone-6.2.0 | `3fc6885a94ec84cb43032fec8ad652849b73dc9c7d9ebd8e4b6444690413df64` |
| ms-2.1.3 | `f6616e15e530ed552f9daa2d3ce71963947c6bc7c98c9b64fd3e673fd02622c6` |
