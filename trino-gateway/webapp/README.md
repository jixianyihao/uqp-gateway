# Trino Gateway web UI

1. Semi UI: https://semi.design/en-US
   - If you want to customize the theme, you can view https://semi.design/dsm/landing
2. Vite: https://vitejs.dev/
3. React: https://react.dev/
4. TypeScript: https://www.typescriptlang.org/
5. Echarts: https://echarts.apache.org/

## Development and testing

The [Web UI development guide](../docs/development.md#web-ui) covers the Maven and pnpm builds, the development server, and the Playwright commands.

Browser tests mock backend calls in `e2e/fixtures.ts` and fail on uncaught exceptions and browser console errors. Run the suite before and after dependency updates.

## Dependencies

Dependencies are pinned to exact versions. The versions of the packages shared
with the [Trino web UI](https://github.com/trinodb/trino/tree/master/core/trino-web-ui)
follow that project, since the web UI here is planned to embed the Trino query
editor, which shares its React stack with the Trino web UI. Report the
differences with:

```
pnpm run sync:check
```

Drift is advisory. Major version updates of the shared packages land here
only after the Trino web UI adopted them.

## Guidelines

The UI follows the [Material Design guidelines](https://m3.material.io/). The following items are specific call outs:

* Use sentence case in labels, buttons, and other UI elements
* Avoid "please" and other filler words.
* Write for a global user base
* Avoid abbreviations.
* Use second person "You ...".

More information is available with the [content design](https://m3.material.io/foundations/content-design/overview)
and other guides.
