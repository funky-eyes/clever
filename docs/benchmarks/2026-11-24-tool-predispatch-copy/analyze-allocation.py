from pathlib import Path
from collections import Counter
import gzip, json
base=Path(__file__).resolve().parent
names=('Snapshot.copy','Snapshot.getTool','Snapshot.findToolsByName','snapshotMatchingToolCount','requireCurrentFederatedToolSnapshot','matchingToolAccess','McpUpstreamClient.invokeInternal','AuthService.constantTime','ObjectNode.deepCopy')
for label in ('priorprofile','afterprofile'):
 path=base/(label+'-alloc.collapsed.gz')
 if not path.exists():continue
 total=0; counts=Counter()
 with gzip.open(path,'rt') as f:
  for line in f:
   stack,weight=line.rstrip().rsplit(' ',1); weight=int(weight);total+=weight
   for key in names:
    if key in stack:counts[key]+=weight
 print(json.dumps({'profile':label,'sample_weighted_bytes':total,'inclusive_sampled_percent':{k:counts[k]/total*100 for k in names}},sort_keys=True))
