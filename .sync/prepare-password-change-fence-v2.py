from pathlib import Path
p = Path('core/src/main/java/icu/funkye/clever/CleverApplication.java')
text = p.read_text(encoding='utf-8')
old = '''import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.LoginProtectionSettings;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.PasswordHasher;
'''
new = '''import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.LoginProtectionSettings;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
'''
if text.count(old) != 1:
    raise SystemExit('CleverApplication auth import anchor changed')
p.write_text(text.replace(old, new, 1), encoding='utf-8')
print('prepared password-change materializer import anchor')
