-- qits-3950: a RELEASE lease at 0 MB now runs under the small idle limit, and its owner grows it for
-- each command. A live one made before this ran under the fixed limit in its spec at 0 MB (a
-- preparer 6144m, a request container 1g). It is given that many MB here, so this deploy never
-- shrinks a container under a command that runs in it now. Its owner gives the memory back once its
-- commands end.
update lease
set release_memory = case
        when spec -> 'limits' ->> 'memory' ~ '^[0-9]+[mM]$'
            then substring(spec -> 'limits' ->> 'memory' from '^[0-9]+')::int
        when spec -> 'limits' ->> 'memory' ~ '^[0-9]+[gG]$'
            then substring(spec -> 'limits' ->> 'memory' from '^[0-9]+')::int * 1024
        else 0
    end
where slot_type = 'RELEASE'
  and state <> 'ENDED'
  and release_memory = 0;
