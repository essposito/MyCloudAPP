#!/usr/bin/env python3
"""Configura la firma release in android/app/build.gradle (usa release.jks e le variabili KS_PASS, KEY_ALIAS, KEY_PASS)."""
import re, sys
G = 'android/app/build.gradle'
g = open(G, encoding='utf-8').read()
if 'signingConfigs' in g:
    print('Firma già configurata'); sys.exit(0)
g, n = re.subn(r'(buildTypes\s*\{\s*release\s*\{)', r'\1\n            signingConfig signingConfigs.release', g, count=1)
if n != 1:
    sys.exit('buildTypes.release non trovato in ' + G)
blk = """    signingConfigs {
        release {
            storeFile file('release.jks')
            storePassword System.getenv('KS_PASS')
            keyAlias System.getenv('KEY_ALIAS')
            keyPassword System.getenv('KEY_PASS')
        }
    }
"""
g, n = re.subn(r'(\n\s*)buildTypes \{', '\n' + blk + r'\1buildTypes {', g, count=1)
if n != 1:
    sys.exit('buildTypes non trovato in ' + G)
open(G, 'w', encoding='utf-8').write(g)
print('Firma release configurata')
