// One-time v0.3.3 signature rotation. The backup contains only authenticated ciphertext.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {execFileSync} from 'node:child_process';

const directory = process.argv[2];
const backup = process.argv[3];
if (!directory || !backup) throw new Error('Usage: node create_release_key.mjs TEMP_DIR ENCRYPTED_BACKUP');
fs.mkdirSync(directory, {recursive: true, mode: 0o700});
const keystore = path.join(directory, 'ophelia-release.p12');
if (fs.existsSync(keystore)) throw new Error('Refusing to overwrite a signing key');
const password = crypto.randomBytes(32).toString('base64url');
const alias = 'ophelia';
execFileSync('keytool', ['-genkeypair', '-storetype', 'PKCS12', '-keystore', keystore,
  '-alias', alias, '-keyalg', 'RSA', '-keysize', '4096', '-validity', '10000',
  '-dname', 'CN=Ophelia, OU=Release, O=B4479', '-storepass:env', 'OPHELIA_KEYPASS',
  '-keypass:env', 'OPHELIA_KEYPASS'], {env: {...process.env, OPHELIA_KEYPASS: password}, stdio: 'pipe'});
const payload = Buffer.from(JSON.stringify({keystore: fs.readFileSync(keystore).toString('base64'),
  password, alias, createdAt: new Date().toISOString(), sourceCommit: process.env.GITHUB_SHA}));
const key = crypto.randomBytes(32), iv = crypto.randomBytes(12);
const aad = Buffer.from('Ophelia signing backup v1');
const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
cipher.setAAD(aad);
const ciphertext = Buffer.concat([cipher.update(payload), cipher.final()]);
const wrapped = crypto.publicEncrypt({key: fs.readFileSync('release/signing-backup-public.pem'),
  padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256'}, key);
fs.writeFileSync(backup, JSON.stringify({version:1,algorithm:'RSA-OAEP-SHA256+AES-256-GCM',
  wrappedKey:wrapped.toString('base64'),iv:iv.toString('base64'),tag:cipher.getAuthTag().toString('base64'),
  ciphertext:ciphertext.toString('base64')}));
fs.writeFileSync(path.join(directory,'password.txt'), password, {mode:0o600});
payload.fill(0); key.fill(0);
console.log('Signing key created and encrypted recovery backup prepared.');
