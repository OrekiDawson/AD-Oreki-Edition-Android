import path from "node:path";
import { createRequire } from "node:module";

const [file, name] = process.argv.slice(2);
if (!file || !/^android-observation-[0-9]+-[0-9]+$/.test(name || "")) {
  throw new Error("invalid checkpoint upload arguments");
}
const moduleRoot = process.env.ANDROID_OBSERVER_ARTIFACT_MODULE;
if (!moduleRoot || !path.isAbsolute(moduleRoot)) throw new Error("missing absolute artifact module root");
const require = createRequire(path.join(moduleRoot, "package.json"));
const { DefaultArtifactClient } = require("@actions/artifact");
const absolute = path.resolve(file);
await new DefaultArtifactClient().uploadArtifact(name, [absolute], path.dirname(absolute), { retentionDays: 7 });
