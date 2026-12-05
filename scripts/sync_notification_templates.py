# Aggiorna i default e aggiunge soltanto i modelli correnti mancanti.
"""Refresh shipped defaults; create missing current templates without replacing customization."""
import argparse
import os
import tempfile
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]

# Ricava il valore da usare nel passaggio successivo del flusso per regole e consegna degli avvisi.
def sync(source,destination):
    updated=created=0
    for file in sorted(source.glob('*/*.txt')):
        relative=file.relative_to(source)
        default=destination/'defaults'/relative
        current=destination/'current'/relative
        default.parent.mkdir(parents=True,exist_ok=True)
        current.parent.mkdir(parents=True,exist_ok=True)
        temp=default.with_suffix(default.suffix+'.next')
        temp.write_bytes(file.read_bytes());temp.chmod(0o644);temp.replace(default);updated+=1
        fd, temporary = tempfile.mkstemp(dir=current.parent, prefix='.template-')
        try:
            with os.fdopen(fd,'wb') as output: output.write(file.read_bytes())
            os.chmod(temporary,0o644)
            try: os.link(temporary,current)  # Atomic create-if-absent, never replace.
            except FileExistsError: continue
            created+=1
        finally: os.unlink(temporary)
    return updated,created

# Aggiorna i default e aggiunge soltanto i modelli correnti mancanti.
def main():
    os.umask(0o022)  # Templates are non-secret and must be readable by container UID 10001.
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--destination',type=Path,required=True)
    args=parser.parse_args()
    updated,created=sync(ROOT/'server/notification_templates/defaults',args.destination)
    print(f'Templates: {updated} defaults updated; {created} missing current files created; existing current files preserved.')

if __name__=='__main__':main()
