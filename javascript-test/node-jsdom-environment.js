"use strict";

// Jest's node environment with jsdom's JSDOM class as the global JSDOM, for a spec that builds
// its own windows (one per page it loads). jsdom 27.0.1 and later pull in packages that are ES
// modules only (parse5 8, @exodus/bytes), which Jest's CommonJS runtime can't require() without
// --experimental-vm-modules (Node 24.9 and later); this file is loaded by Node itself, where it
// can, and passes JSDOM in.
const { TestEnvironment: NodeEnvironment } = require("jest-environment-node");
const { JSDOM } = require("jsdom");

class NodeJSDOMEnvironment extends NodeEnvironment {
    constructor(config, context) {
        super(config, context);
        this.global.JSDOM = JSDOM;
    }
}

module.exports = NodeJSDOMEnvironment;
