"use strict";

// Jest's node environment with jsdom's JSDOM class as the global JSDOM, for a spec that builds
// its own windows (one per page it loads). jsdom 27.0.1 and later run on parse5 8, an ES module,
// which a spec can't require() inside Jest on Node 22 (Jest's require of an ES module needs
// Node 24.9 and --experimental-vm-modules); this file is loaded by Node itself, where it can.
const { TestEnvironment: NodeEnvironment } = require("jest-environment-node");
const { JSDOM } = require("jsdom");

class NodeJSDOMEnvironment extends NodeEnvironment {
    constructor(config, context) {
        super(config, context);
        this.global.JSDOM = JSDOM;
    }
}

module.exports = NodeJSDOMEnvironment;
