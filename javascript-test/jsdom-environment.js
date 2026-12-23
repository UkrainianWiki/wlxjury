"use strict";

// Jest's jsdom environment on the jsdom this folder pins (package.json), not the one
// jest-environment-jsdom 30 depends on (jsdom 26, whose parse5 7 has GHSA-wp8c-jm64-5g84).
// It is jest-environment-jsdom's own code, given another jsdom.
const JSDOMEnvironment = require("@jest/environment-jsdom-abstract").default;
const jsdom = require("jsdom");

class PinnedJSDOMEnvironment extends JSDOMEnvironment {
    constructor(config, context) {
        super(config, context, jsdom);
    }
}

module.exports = PinnedJSDOMEnvironment;
