// Runs :kuilt-identity's virtual-authenticator test in Chrome with a CDP virtual authenticator
// (#3958), so BrowserPasskeys' bridge meets a real navigator.credentials: a real attestation, a real
// assertion, a real COSE key. Kotlin's Karma integration appends this file to karma.conf.js after its
// own browser setup, so the browser list below replaces the ChromeHeadless one the Gradle DSL names.
//
// The authenticator is added over the Chrome DevTools Protocol (WebAuthn.addVirtualAuthenticator)
// before the page loads Karma, with presence and verification answered automatically, so no prompt
// waits on a person. Its id is set on every frame as `kuiltVirtualAuthenticator`, and the test's first
// assertion is that it is there (the rig fired).
//
// Playwright drives the system's Google Chrome (`channel: "chrome"`), which the GitHub macOS and
// Linux images carry, rather than a Chromium build only a download would fetch. Its `launch` keeps the
// browser on a pipe it owns, so `close` ends it (see karma-webkit.d/webkit.js for why that matters).
const { chromium } = require("playwright-core");

function ChromeWithPasskey(baseBrowserDecorator, logger) {
    baseBrowserDecorator(this);
    const log = logger.create("launcher.ChromeWithPasskey");
    let browser = null;

    this._start = (url) => {
        chromium.launch({ channel: "chrome", headless: true })
            .then(async (launched) => {
                browser = launched;
                log.info(`Chrome ${launched.version()}`);
                const page = await launched.newPage();
                const cdp = await page.context().newCDPSession(page);
                await cdp.send("WebAuthn.enable");
                const { authenticatorId } = await cdp.send("WebAuthn.addVirtualAuthenticator", {
                    options: {
                        protocol: "ctap2",
                        transport: "internal",
                        hasResidentKey: true,
                        hasUserVerification: true,
                        isUserVerified: true,
                        automaticPresenceSimulation: true,
                    },
                });
                log.info(`virtual authenticator ${authenticatorId}`);
                // The test's rig check reads this, in every frame Karma opens. The browser's own
                // isUserVerifyingPlatformAuthenticatorAvailable cannot be it: Chrome on a Mac answers
                // true with no virtual authenticator, and the create then waits for a person.
                await page.addInitScript((id) => { globalThis.kuiltVirtualAuthenticator = id; }, authenticatorId);
                await page.goto(url);
            })
            .catch((error) => {
                log.error(`Chrome with a virtual authenticator failed to start: ${error && error.stack || error}`);
                this._done("failure");
            });
    };

    this.on("kill", (done) => {
        const closing = browser ? browser.close() : Promise.resolve();
        browser = null;
        closing
            .catch((error) => log.warn(`closing Chrome: ${error}`))
            .then(() => done());
    });
}
ChromeWithPasskey.prototype.name = "ChromeWithPasskey";
ChromeWithPasskey.$inject = ["baseBrowserDecorator", "logger"];

config.plugins = config.plugins || [];
config.plugins.push({ "launcher:ChromeWithPasskey": ["type", ChromeWithPasskey] });
config.browsers = ["ChromeWithPasskey"];
