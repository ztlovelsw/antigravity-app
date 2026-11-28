import path from 'node:path';

export type FileCategory =
  | 'code'
  | 'markdown'
  | 'text'
  | 'json'
  | 'csv'
  | 'html'
  | 'svg'
  | 'image'
  | 'pdf'
  | 'audio'
  | 'video'
  | 'office'
  | 'archive'
  | 'database'
  | 'binary';

export interface FileTypeDescriptor {
  mimeType: string;
  extension: string;
  category: FileCategory;
  isBinary: boolean;
}

interface ExtensionEntry {
  mimeType: string;
  category: FileCategory;
  isBinary: boolean;
}

const EXTENSION_MAP: Record<string, ExtensionEntry> = {
  // Images
  '.png': { mimeType: 'image/png', category: 'image', isBinary: true },
  '.jpg': { mimeType: 'image/jpeg', category: 'image', isBinary: true },
  '.jpeg': { mimeType: 'image/jpeg', category: 'image', isBinary: true },
  '.jpe': { mimeType: 'image/jpeg', category: 'image', isBinary: true },
  '.webp': { mimeType: 'image/webp', category: 'image', isBinary: true },
  '.gif': { mimeType: 'image/gif', category: 'image', isBinary: true },
  '.bmp': { mimeType: 'image/bmp', category: 'image', isBinary: true },
  '.ico': { mimeType: 'image/x-icon', category: 'image', isBinary: true },
  '.heic': { mimeType: 'image/heic', category: 'image', isBinary: true },
  '.heif': { mimeType: 'image/heif', category: 'image', isBinary: true },
  '.avif': { mimeType: 'image/avif', category: 'image', isBinary: true },
  '.tif': { mimeType: 'image/tiff', category: 'image', isBinary: true },
  '.tiff': { mimeType: 'image/tiff', category: 'image', isBinary: true },

  // SVG & Web
  '.svg': { mimeType: 'image/svg+xml', category: 'svg', isBinary: false },
  '.html': { mimeType: 'text/html; charset=utf-8', category: 'html', isBinary: false },
  '.htm': { mimeType: 'text/html; charset=utf-8', category: 'html', isBinary: false },
  '.xhtml': { mimeType: 'application/xhtml+xml; charset=utf-8', category: 'html', isBinary: false },

  // PDF
  '.pdf': { mimeType: 'application/pdf', category: 'pdf', isBinary: true },

  // Audio
  '.mp3': { mimeType: 'audio/mpeg', category: 'audio', isBinary: true },
  '.wav': { mimeType: 'audio/wav', category: 'audio', isBinary: true },
  '.ogg': { mimeType: 'audio/ogg', category: 'audio', isBinary: true },
  '.oga': { mimeType: 'audio/ogg', category: 'audio', isBinary: true },
  '.opus': { mimeType: 'audio/opus', category: 'audio', isBinary: true },
  '.m4a': { mimeType: 'audio/mp4', category: 'audio', isBinary: true },
  '.aac': { mimeType: 'audio/aac', category: 'audio', isBinary: true },
  '.flac': { mimeType: 'audio/flac', category: 'audio', isBinary: true },
  '.amr': { mimeType: 'audio/amr', category: 'audio', isBinary: true },
  '.wma': { mimeType: 'audio/x-ms-wma', category: 'audio', isBinary: true },
  '.mid': { mimeType: 'audio/midi', category: 'audio', isBinary: true },
  '.midi': { mimeType: 'audio/midi', category: 'audio', isBinary: true },
  '.weba': { mimeType: 'audio/webm', category: 'audio', isBinary: true },

  // Video
  '.mp4': { mimeType: 'video/mp4', category: 'video', isBinary: true },
  '.m4v': { mimeType: 'video/x-m4v', category: 'video', isBinary: true },
  '.webm': { mimeType: 'video/webm', category: 'video', isBinary: true },
  '.mkv': { mimeType: 'video/x-matroska', category: 'video', isBinary: true },
  '.mov': { mimeType: 'video/quicktime', category: 'video', isBinary: true },
  '.avi': { mimeType: 'video/x-msvideo', category: 'video', isBinary: true },
  '.3gp': { mimeType: 'video/3gpp', category: 'video', isBinary: true },
  '.3g2': { mimeType: 'video/3gpp2', category: 'video', isBinary: true },
  '.wmv': { mimeType: 'video/x-ms-wmv', category: 'video', isBinary: true },
  '.flv': { mimeType: 'video/x-flv', category: 'video', isBinary: true },

  // Office & E-books
  '.docx': {
    mimeType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    category: 'office',
    isBinary: true,
  },
  '.xlsx': {
    mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    category: 'office',
    isBinary: true,
  },
  '.pptx': {
    mimeType: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
    category: 'office',
    isBinary: true,
  },
  '.doc': { mimeType: 'application/msword', category: 'office', isBinary: true },
  '.xls': { mimeType: 'application/vnd.ms-excel', category: 'office', isBinary: true },
  '.ppt': { mimeType: 'application/vnd.ms-powerpoint', category: 'office', isBinary: true },
  '.odt': { mimeType: 'application/vnd.oasis.opendocument.text', category: 'office', isBinary: true },
  '.ods': { mimeType: 'application/vnd.oasis.opendocument.spreadsheet', category: 'office', isBinary: true },
  '.odp': { mimeType: 'application/vnd.oasis.opendocument.presentation', category: 'office', isBinary: true },
  '.epub': { mimeType: 'application/epub+zip', category: 'office', isBinary: true },
  '.rtf': { mimeType: 'application/rtf', category: 'office', isBinary: false },

  // Archives & Packages
  '.zip': { mimeType: 'application/zip', category: 'archive', isBinary: true },
  '.jar': { mimeType: 'application/java-archive', category: 'archive', isBinary: true },
  '.apk': { mimeType: 'application/vnd.android.package-archive', category: 'archive', isBinary: true },
  '.aab': { mimeType: 'application/octet-stream', category: 'archive', isBinary: true },
  '.aar': { mimeType: 'application/zip', category: 'archive', isBinary: true },
  '.war': { mimeType: 'application/java-archive', category: 'archive', isBinary: true },
  '.ear': { mimeType: 'application/java-archive', category: 'archive', isBinary: true },
  '.whl': { mimeType: 'application/zip', category: 'archive', isBinary: true },
  '.tar': { mimeType: 'application/x-tar', category: 'archive', isBinary: true },
  '.gz': { mimeType: 'application/gzip', category: 'archive', isBinary: true },
  '.tgz': { mimeType: 'application/gzip', category: 'archive', isBinary: true },
  '.bz2': { mimeType: 'application/x-bzip2', category: 'archive', isBinary: true },
  '.xz': { mimeType: 'application/x-xz', category: 'archive', isBinary: true },
  '.7z': { mimeType: 'application/x-7z-compressed', category: 'archive', isBinary: true },
  '.rar': { mimeType: 'application/vnd.rar', category: 'archive', isBinary: true },
  '.zst': { mimeType: 'application/zstd', category: 'archive', isBinary: true },

  // Databases
  '.db': { mimeType: 'application/vnd.sqlite3', category: 'database', isBinary: true },
  '.sqlite': { mimeType: 'application/vnd.sqlite3', category: 'database', isBinary: true },
  '.sqlite3': { mimeType: 'application/vnd.sqlite3', category: 'database', isBinary: true },
  '.db3': { mimeType: 'application/vnd.sqlite3', category: 'database', isBinary: true },

  // Markdown
  '.md': { mimeType: 'text/markdown; charset=utf-8', category: 'markdown', isBinary: false },
  '.markdown': { mimeType: 'text/markdown; charset=utf-8', category: 'markdown', isBinary: false },
  '.mdx': { mimeType: 'text/markdown; charset=utf-8', category: 'markdown', isBinary: false },
  '.mkd': { mimeType: 'text/markdown; charset=utf-8', category: 'markdown', isBinary: false },

  // JSON & Notebooks
  '.json': { mimeType: 'application/json; charset=utf-8', category: 'json', isBinary: false },
  '.jsonl': { mimeType: 'application/x-ndjson; charset=utf-8', category: 'json', isBinary: false },
  '.ndjson': { mimeType: 'application/x-ndjson; charset=utf-8', category: 'json', isBinary: false },
  '.jsonc': { mimeType: 'application/json; charset=utf-8', category: 'json', isBinary: false },
  '.json5': { mimeType: 'application/json; charset=utf-8', category: 'json', isBinary: false },
  '.geojson': { mimeType: 'application/geo+json; charset=utf-8', category: 'json', isBinary: false },
  '.har': { mimeType: 'application/json; charset=utf-8', category: 'json', isBinary: false },
  '.ipynb': { mimeType: 'application/json; charset=utf-8', category: 'json', isBinary: false },

  // Tabular data
  '.csv': { mimeType: 'text/csv; charset=utf-8', category: 'csv', isBinary: false },
  '.tsv': { mimeType: 'text/tab-separated-values; charset=utf-8', category: 'csv', isBinary: false },

  // Source Code & Config
  '.kt': { mimeType: 'text/x-kotlin; charset=utf-8', category: 'code', isBinary: false },
  '.kts': { mimeType: 'text/x-kotlin; charset=utf-8', category: 'code', isBinary: false },
  '.java': { mimeType: 'text/x-java-source; charset=utf-8', category: 'code', isBinary: false },
  '.ts': { mimeType: 'text/typescript; charset=utf-8', category: 'code', isBinary: false },
  '.tsx': { mimeType: 'text/typescript; charset=utf-8', category: 'code', isBinary: false },
  '.mts': { mimeType: 'text/typescript; charset=utf-8', category: 'code', isBinary: false },
  '.cts': { mimeType: 'text/typescript; charset=utf-8', category: 'code', isBinary: false },
  '.js': { mimeType: 'text/javascript; charset=utf-8', category: 'code', isBinary: false },
  '.jsx': { mimeType: 'text/javascript; charset=utf-8', category: 'code', isBinary: false },
  '.mjs': { mimeType: 'text/javascript; charset=utf-8', category: 'code', isBinary: false },
  '.cjs': { mimeType: 'text/javascript; charset=utf-8', category: 'code', isBinary: false },
  '.py': { mimeType: 'text/x-python; charset=utf-8', category: 'code', isBinary: false },
  '.pyw': { mimeType: 'text/x-python; charset=utf-8', category: 'code', isBinary: false },
  '.pyi': { mimeType: 'text/x-python; charset=utf-8', category: 'code', isBinary: false },
  '.c': { mimeType: 'text/x-c; charset=utf-8', category: 'code', isBinary: false },
  '.h': { mimeType: 'text/x-c; charset=utf-8', category: 'code', isBinary: false },
  '.cpp': { mimeType: 'text/x-c++src; charset=utf-8', category: 'code', isBinary: false },
  '.cc': { mimeType: 'text/x-c++src; charset=utf-8', category: 'code', isBinary: false },
  '.cxx': { mimeType: 'text/x-c++src; charset=utf-8', category: 'code', isBinary: false },
  '.hpp': { mimeType: 'text/x-c++hdr; charset=utf-8', category: 'code', isBinary: false },
  '.hh': { mimeType: 'text/x-c++hdr; charset=utf-8', category: 'code', isBinary: false },
  '.cs': { mimeType: 'text/x-csharp; charset=utf-8', category: 'code', isBinary: false },
  '.go': { mimeType: 'text/x-go; charset=utf-8', category: 'code', isBinary: false },
  '.rs': { mimeType: 'text/x-rust; charset=utf-8', category: 'code', isBinary: false },
  '.swift': { mimeType: 'text/x-swift; charset=utf-8', category: 'code', isBinary: false },
  '.m': { mimeType: 'text/x-objcsrc; charset=utf-8', category: 'code', isBinary: false },
  '.mm': { mimeType: 'text/x-objcsrc; charset=utf-8', category: 'code', isBinary: false },
  '.dart': { mimeType: 'text/x-dart; charset=utf-8', category: 'code', isBinary: false },
  '.rb': { mimeType: 'text/x-ruby; charset=utf-8', category: 'code', isBinary: false },
  '.php': { mimeType: 'text/x-php; charset=utf-8', category: 'code', isBinary: false },
  '.scala': { mimeType: 'text/x-scala; charset=utf-8', category: 'code', isBinary: false },
  '.groovy': { mimeType: 'text/x-groovy; charset=utf-8', category: 'code', isBinary: false },
  '.gradle': { mimeType: 'text/x-groovy; charset=utf-8', category: 'code', isBinary: false },
  '.lua': { mimeType: 'text/x-lua; charset=utf-8', category: 'code', isBinary: false },
  '.r': { mimeType: 'text/x-r; charset=utf-8', category: 'code', isBinary: false },
  '.pl': { mimeType: 'text/x-perl; charset=utf-8', category: 'code', isBinary: false },
  '.sh': { mimeType: 'text/x-shellscript; charset=utf-8', category: 'code', isBinary: false },
  '.bash': { mimeType: 'text/x-shellscript; charset=utf-8', category: 'code', isBinary: false },
  '.zsh': { mimeType: 'text/x-shellscript; charset=utf-8', category: 'code', isBinary: false },
  '.fish': { mimeType: 'text/x-shellscript; charset=utf-8', category: 'code', isBinary: false },
  '.ps1': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.psm1': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.bat': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.cmd': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.sql': { mimeType: 'application/sql; charset=utf-8', category: 'code', isBinary: false },
  '.graphql': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.gql': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.proto': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.css': { mimeType: 'text/css; charset=utf-8', category: 'code', isBinary: false },
  '.scss': { mimeType: 'text/x-scss; charset=utf-8', category: 'code', isBinary: false },
  '.sass': { mimeType: 'text/x-sass; charset=utf-8', category: 'code', isBinary: false },
  '.less': { mimeType: 'text/x-less; charset=utf-8', category: 'code', isBinary: false },
  '.xml': { mimeType: 'application/xml; charset=utf-8', category: 'code', isBinary: false },
  '.xsl': { mimeType: 'application/xml; charset=utf-8', category: 'code', isBinary: false },
  '.xsd': { mimeType: 'application/xml; charset=utf-8', category: 'code', isBinary: false },
  '.plist': { mimeType: 'application/xml; charset=utf-8', category: 'code', isBinary: false },
  '.xaml': { mimeType: 'application/xml; charset=utf-8', category: 'code', isBinary: false },
  '.vue': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.svelte': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.astro': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.yaml': { mimeType: 'text/yaml; charset=utf-8', category: 'code', isBinary: false },
  '.yml': { mimeType: 'text/yaml; charset=utf-8', category: 'code', isBinary: false },
  '.toml': { mimeType: 'application/toml; charset=utf-8', category: 'code', isBinary: false },
  '.ini': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.cfg': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.conf': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.properties': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.env': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.dockerfile': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.tf': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.hcl': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.nix': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.zig': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.ex': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.exs': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.hs': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.cmake': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.mk': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.diff': { mimeType: 'text/x-diff; charset=utf-8', category: 'code', isBinary: false },
  '.patch': { mimeType: 'text/x-diff; charset=utf-8', category: 'code', isBinary: false },
  '.sol': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.glsl': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },
  '.wgsl': { mimeType: 'text/plain; charset=utf-8', category: 'code', isBinary: false },

  // Plain Text & Logs
  '.txt': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.log': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.out': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.err': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.srt': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.vtt': { mimeType: 'text/vtt; charset=utf-8', category: 'text', isBinary: false },
  '.lrc': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.pem': { mimeType: 'application/x-pem-file', category: 'text', isBinary: false },
  '.crt': { mimeType: 'application/x-x509-ca-cert', category: 'text', isBinary: false },
  '.pub': { mimeType: 'text/plain; charset=utf-8', category: 'text', isBinary: false },
  '.ics': { mimeType: 'text/calendar; charset=utf-8', category: 'text', isBinary: false },
  '.vcf': { mimeType: 'text/vcard; charset=utf-8', category: 'text', isBinary: false },

  // Common Binary Formats
  '.exe': { mimeType: 'application/vnd.microsoft.portable-executable', category: 'binary', isBinary: true },
  '.dll': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.so': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.dylib': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.wasm': { mimeType: 'application/wasm', category: 'binary', isBinary: true },
  '.class': { mimeType: 'application/java-vm', category: 'binary', isBinary: true },
  '.dex': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.ttf': { mimeType: 'font/ttf', category: 'binary', isBinary: true },
  '.otf': { mimeType: 'font/otf', category: 'binary', isBinary: true },
  '.woff': { mimeType: 'font/woff', category: 'binary', isBinary: true },
  '.woff2': { mimeType: 'font/woff2', category: 'binary', isBinary: true },
  '.bin': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.dat': { mimeType: 'application/octet-stream', category: 'binary', isBinary: true },
  '.iso': { mimeType: 'application/x-iso9660-image', category: 'binary', isBinary: true },
  '.dmg': { mimeType: 'application/x-apple-diskimage', category: 'binary', isBinary: true },
  '.msi': { mimeType: 'application/x-msi', category: 'binary', isBinary: true },
  '.deb': { mimeType: 'application/vnd.debian.binary-package', category: 'binary', isBinary: true },
  '.rpm': { mimeType: 'application/x-rpm', category: 'binary', isBinary: true },
};

const KNOWN_TEXT_BASENAMES = new Set([
  'makefile',
  'gnumakefile',
  'dockerfile',
  'containerfile',
  'jenkinsfile',
  'vagrantfile',
  'procfile',
  'gemfile',
  'rakefile',
  'podfile',
  'fastfile',
  'brewfile',
  'gradlew',
  'mvnw',
  'license',
  'licence',
  'readme',
  'changelog',
  'authors',
  'contributing',
  'codeowners',
  'notice',
  'todo',
  'hosts',
  '.env',
  '.env.local',
  '.env.example',
  '.env.development',
  '.env.production',
  '.gitignore',
  '.gitattributes',
  '.gitmodules',
  '.editorconfig',
  '.dockerignore',
  '.npmrc',
  '.yarnrc',
  '.nvmrc',
  '.prettierrc',
  '.eslintrc',
  '.browserslistrc',
  '.htaccess',
]);

export function hasUtf16Bom(buf: Buffer): 'utf16le' | 'utf16be' | null {
  if (buf.length < 2) return null;
  if (buf[0] === 0xff && buf[1] === 0xfe) return 'utf16le';
  if (buf[0] === 0xfe && buf[1] === 0xff) return 'utf16be';
  return null;
}

export function isBufferLikelyBinary(buf: Buffer): boolean {
  if (buf.length === 0) return false;
  if (hasUtf16Bom(buf) !== null) return false;

  const limit = Math.min(buf.length, 8192);
  let suspicious = 0;
  for (let i = 0; i < limit; i += 1) {
    const byte = buf[i];
    if (byte === 0) return true;
    // Allow tab (9), LF (10), VT (11), FF (12), CR (13), ESC (27)
    if (byte < 9 || (byte > 13 && byte < 32 && byte !== 27)) {
      suspicious += 1;
    }
  }
  return suspicious / limit > 0.1;
}

export function decodeTextBuffer(buf: Buffer, truncated = false): string {
  const utf16 = hasUtf16Bom(buf);
  if (utf16 === 'utf16le') {
    let body = buf.subarray(2);
    if (truncated && body.length % 2 === 1) {
      body = body.subarray(0, body.length - 1);
    }
    return body.toString('utf16le');
  }
  if (utf16 === 'utf16be') {
    let body = Buffer.from(buf.subarray(2));
    if (truncated && body.length % 2 === 1) {
      body = body.subarray(0, body.length - 1);
    }
    for (let i = 0; i + 1 < body.length; i += 2) {
      const tmp = body[i];
      body[i] = body[i + 1];
      body[i + 1] = tmp;
    }
    return body.toString('utf16le');
  }
  // Strip UTF-8 BOM if present
  let utf8Slice =
    buf.length >= 3 && buf[0] === 0xef && buf[1] === 0xbb && buf[2] === 0xbf ? buf.subarray(3) : buf;
  if (truncated && utf8Slice.length > 0) {
    utf8Slice = trimIncompleteTrailingUtf8(utf8Slice);
  }
  return utf8Slice.toString('utf8');
}

function trimIncompleteTrailingUtf8(buf: Buffer): Buffer {
  const len = buf.length;
  if (len === 0) return buf;
  // Walk back over up to 3 trailing UTF-8 continuation bytes (10xxxxxx)
  let cont = 0;
  while (cont < 3 && cont < len && (buf[len - 1 - cont] & 0xc0) === 0x80) {
    cont += 1;
  }
  const leadIdx = len - 1 - cont;
  if (leadIdx < 0) return buf;
  const lead = buf[leadIdx];
  // ASCII byte (0xxxxxxx): nothing incomplete at tail
  if ((lead & 0x80) === 0) return buf;
  let expectedLen = 0;
  if ((lead & 0xe0) === 0xc0) expectedLen = 2;
  else if ((lead & 0xf0) === 0xe0) expectedLen = 3;
  else if ((lead & 0xf8) === 0xf0) expectedLen = 4;
  else return buf; // invalid lead byte, let decoder handle
  const actualLen = cont + 1;
  return actualLen < expectedLen ? buf.subarray(0, leadIdx) : buf;
}

export function detectFileDescriptor(fileName: string, sampleBuf?: Buffer): FileTypeDescriptor {
  const baseName = path.basename(fileName || '').trim();
  const lowerBase = baseName.toLowerCase();
  const ext = path.extname(lowerBase);

  // Special compound archive check
  if (lowerBase.endsWith('.tar.gz') || lowerBase.endsWith('.tar.bz2') || lowerBase.endsWith('.tar.xz')) {
    return {
      mimeType: lowerBase.endsWith('.tar.gz') ? 'application/gzip' : 'application/octet-stream',
      extension: ext,
      category: 'archive',
      isBinary: true,
    };
  }

  // Known extension match
  const mapped = ext ? EXTENSION_MAP[ext] : undefined;
  if (mapped) {
    // Guard against misnamed binary files with text extensions if sample is provided
    if (!mapped.isBinary && sampleBuf && sampleBuf.length > 0 && isBufferLikelyBinary(sampleBuf)) {
      return {
        mimeType: 'application/octet-stream',
        extension: ext,
        category: 'binary',
        isBinary: true,
      };
    }
    return {
      mimeType: mapped.mimeType,
      extension: ext,
      category: mapped.category,
      isBinary: mapped.isBinary,
    };
  }

  // Known extensionless / dotfile text names
  if (
    KNOWN_TEXT_BASENAMES.has(lowerBase) ||
    lowerBase.startsWith('.env.') ||
    lowerBase.startsWith('dockerfile.') ||
    lowerBase.startsWith('makefile.')
  ) {
    const binary = sampleBuf ? isBufferLikelyBinary(sampleBuf) : false;
    return {
      mimeType: binary ? 'application/octet-stream' : 'text/plain; charset=utf-8',
      extension: ext,
      category: binary ? 'binary' : 'code',
      isBinary: binary,
    };
  }

  // SQLite magic header sniffing ("SQLite format 3\0")
  if (sampleBuf && sampleBuf.length >= 16 && sampleBuf.subarray(0, 16).toString('ascii') === 'SQLite format 3\u0000') {
    return {
      mimeType: 'application/vnd.sqlite3',
      extension: ext,
      category: 'database',
      isBinary: true,
    };
  }

  // Fallback sniffing when sample bytes are available
  if (sampleBuf) {
    const binary = isBufferLikelyBinary(sampleBuf);
    return {
      mimeType: binary ? 'application/octet-stream' : 'text/plain; charset=utf-8',
      extension: ext,
      category: binary ? 'binary' : 'text',
      isBinary: binary,
    };
  }

  return {
    mimeType: 'application/octet-stream',
    extension: ext,
    category: 'binary',
    isBinary: true,
  };
}

export function buildContentDisposition(fileName: string, disposition: 'inline' | 'attachment'): string {
  const safeBase = path.basename((fileName || 'file').trim()).replace(/[\r\n]/g, '_') || 'file';
  const asciiFallback = safeBase.replace(/[^\x20-\x7e]/g, '_').replace(/["\\]/g, '_') || 'file';
  const encodedUtf8 = encodeURIComponent(safeBase).replace(
    /['()*]/g,
    (ch) => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`
  );
  return `${disposition}; filename="${asciiFallback}"; filename*=UTF-8''${encodedUtf8}`;
}

export type ByteRangeParseResult =
  | { kind: 'none' }
  | { kind: 'invalid' }
  | { kind: 'valid'; start: number; end: number };

export function parseByteRange(rangeHeader: string | undefined, totalSize: number): ByteRangeParseResult {
  if (!rangeHeader) return { kind: 'none' };
  const trimmed = rangeHeader.trim();
  if (!trimmed.toLowerCase().startsWith('bytes=')) return { kind: 'invalid' };
  if (totalSize <= 0) return { kind: 'invalid' };

  const spec = trimmed.slice(6).split(',')[0]?.trim() ?? '';
  const match = /^(\d*)-(\d*)$/.exec(spec);
  if (!match) return { kind: 'invalid' };

  const startStr = match[1];
  const endStr = match[2];
  if (!startStr && !endStr) return { kind: 'invalid' };

  let start: number;
  let end: number;

  if (!startStr) {
    // Suffix range: bytes=-500
    const suffixLength = Number(endStr);
    if (!Number.isSafeInteger(suffixLength) || suffixLength <= 0) return { kind: 'invalid' };
    start = Math.max(0, totalSize - suffixLength);
    end = totalSize - 1;
  } else {
    start = Number(startStr);
    end = endStr ? Number(endStr) : totalSize - 1;
    if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end)) return { kind: 'invalid' };
    if (start < 0 || start >= totalSize) return { kind: 'invalid' };
    end = Math.min(end, totalSize - 1);
    if (end < start) return { kind: 'invalid' };
  }

  return { kind: 'valid', start, end };
}
