// Test-only stand-in for Google Identity Services (https://accounts.google.com/gsi/client). Served only by
// e2e/serve-dist.ts at /__e2e__/gsi/client; never part of a build. It talks to no one.
// The button's credential is "fake-<account>.<nonce>"; set sessionStorage "fakeGis.account" to "no-account"
// to get the mock API's 403 no_account, or to a read scenario from SCENARIOS in e2e/mock-api.ts.
(() => {
  let config = null;
  const account = () => sessionStorage.getItem("fakeGis.account") || "known";
  const issue = () => {
    if (!config || typeof config.callback !== "function") throw new Error("fake GIS: initialize() first");
    config.callback({ credential: `fake-${account()}.${config.nonce || ""}`, select_by: "btn" });
  };
  window.google = {
    accounts: {
      id: {
        initialize(c) {
          config = c;
        },
        renderButton(parent) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "fake-gis-button";
          b.textContent = "Sign in with Google (test)";
          b.addEventListener("click", issue);
          parent.replaceChildren(b);
        },
        prompt() {},
        cancel() {},
        disableAutoSelect() {},
      },
    },
  };
})();
