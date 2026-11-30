/** @type {import('dependency-cruiser').IConfiguration} */
module.exports = {
  forbidden: [
    {
      name: "shared-stays-independent",
      comment: "Shared UI and utilities stay independent of app composition and product features.",
      severity: "error",
      from: { path: "^src/shared/" },
      to: { path: "^src/(app|features)/" },
    },
    {
      name: "features-do-not-import-app",
      comment: "Feature modules do not depend on the application composition root.",
      severity: "error",
      from: { path: "^src/features/" },
      to: { path: "^src/app/" },
    },
    {
      name: "no-circular",
      comment: "No circular dependencies.",
      severity: "error",
      from: {},
      to: { circular: true },
    },
    {
      name: "album-adapters-do-not-import-presentation",
      severity: "error",
      from: { path: "^src/features/albums/api/" },
      to: { path: "^src/features/albums/((dashboard|dialog|open|workspace)/|model/Presentation\\.ts$)" },
    },
    {
      name: "album-model-does-not-import-adapters-or-presentation",
      severity: "error",
      from: { path: "^src/features/albums/model/" },
      to: { path: "^src/features/albums/((api|dashboard|dialog|open|workspace)/|model/Presentation\\.ts$)" },
    },
    {
      name: "editing-stays-independent-of-albums",
      severity: "error",
      from: { path: "^src/features/editing/" },
      to: { path: "^src/features/albums/" },
    },
    {
      name: "no-orphans",
      comment: "No orphan modules (the entrypoint is exempt).",
      severity: "error",
      from: { orphan: true, pathNot: ["\\.d\\.ts$", "(^|/)main\\.tsx?$"] },
      to: {},
    },
  ],
  options: {
    doNotFollow: { path: "node_modules" },
    tsConfig: { fileName: "tsconfig.json" },
    tsPreCompilationDeps: true,
    enhancedResolveOptions: { extensions: [".ts", ".tsx"] },
  },
};
