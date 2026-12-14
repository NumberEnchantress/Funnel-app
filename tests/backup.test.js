'use strict';
/*
 * Nothing in the app's own storage (the record of what was shown, settings, WebView data) may leave the phone
 * through Android's backup or a phone-to-phone transfer. Android 11 reads allowBackup="false"; Android 12 and
 * later read the data-extraction rules instead, so both must hold, and the rules must exclude every domain.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');

const MAIN = path.join(__dirname, '..', 'app', 'src', 'main');
const DOMAINS = [
  'root', 'file', 'database', 'sharedpref', 'external',
  'device_root', 'device_file', 'device_database', 'device_sharedpref',
];

const stripComments = (s) => s.replace(/<!--[\s\S]*?-->/g, '');

function applicationTag() {
  const manifest = stripComments(fs.readFileSync(path.join(MAIN, 'AndroidManifest.xml'), 'utf8'));
  const m = manifest.match(/<application\b[^>]*>/);
  assert.ok(m, 'manifest has an <application> tag');
  return m[0];
}

function section(xml, name) {
  const m = xml.match(new RegExp(`<${name}\\b[^>]*>([\\s\\S]*?)</${name}>`));
  assert.ok(m, `rules have a <${name}> section`);
  return m[1];
}

function checkSection(body, name) {
  assert.doesNotMatch(body, /<include\b/, `${name}: nothing is included`);
  const excluded = [...body.matchAll(/<exclude\b([^>]*)\/>/g)].map((e) => {
    const domain = (e[1].match(/domain="([^"]*)"/) || [])[1];
    const p = (e[1].match(/path="([^"]*)"/) || [])[1];
    assert.equal(p, '.', `${name}: ${domain} is excluded whole (path=".")`);
    return domain;
  });
  for (const d of DOMAINS) assert.ok(excluded.includes(d), `${name}: domain ${d} is excluded`);
}

test('the manifest turns backup off and points at the data-extraction rules', () => {
  const app = applicationTag();
  assert.match(app, /android:allowBackup="false"/);
  const ref = app.match(/android:dataExtractionRules="@xml\/([A-Za-z0-9_]+)"/);
  assert.ok(ref, 'dataExtractionRules is set');
  assert.ok(fs.existsSync(path.join(MAIN, 'res', 'xml', `${ref[1]}.xml`)), 'the rules file exists');
});

test('the rules exclude every domain from cloud backup and from device transfer', () => {
  const ref = applicationTag().match(/android:dataExtractionRules="@xml\/([A-Za-z0-9_]+)"/)[1];
  const xml = stripComments(fs.readFileSync(path.join(MAIN, 'res', 'xml', `${ref}.xml`), 'utf8'));
  checkSection(section(xml, 'cloud-backup'), 'cloud-backup');
  checkSection(section(xml, 'device-transfer'), 'device-transfer');
});
