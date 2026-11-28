package us.tractat.kuilt.heddle

/**
 * [AllocatorOracleTest]'s recorded trace: what [AllocatorOracleTest.trace] answered for each seed, one
 * string per seed. Written by `AllocatorOracleRecorder`, never by hand; the PR that last changed it says
 * which engine it records.
 */
internal val ALLOCATOR_ORACLE_TRACE: List<String> = listOf(
    """
0 churn none mem=8c132552e765 snap=9ed4d49a3ccf
1 acquire 0.0@root/b/a+2 mem=2095cd7c7af4 snap=6591ec1d7169
2 complete 0.0 done 6/4/0 mem=1c8ffe7e8f2c snap=fac148a28dd8
3 acquire 0.1@root/a+2 mem=fefbeedc0ecb snap=7e12cbbe33f3
4 preview root/a,root/a,root/a mem=fefbeedc0ecb snap=7e12cbbe33f3
5 complete 0.1 done 5/3/0 mem=811e051e92e5 snap=9834f2bea2a0
6 acquire 0.2@root/b/a+3 mem=505b4f50b342 snap=a64d213b7611
7 admit none-waiting mem=505b4f50b342 snap=a64d213b7611
8 complete 0.2 done 3/0/0 mem=505b4f50b342 snap=6f1ae2e71741
9 extend none mem=505b4f50b342 snap=6f1ae2e71741
10 restart 1 (97) mem=505b4f50b342 snap=95b0eaea2eb8
11 acquire 1.0@root/a+1 mem=e0327196e2ba snap=e66d0ae65caf
12 complete 1.0 done 1/0/0 mem=e0327196e2ba snap=8a4c1dc1b024
13 churn none mem=e0327196e2ba snap=8a4c1dc1b024
14 acquire 1.1@root/a+4 mem=592e2cea7a0d snap=bf833da41835
15 acquire 1.2@root/b/a+1 mem=934aae74464a snap=9b646fe9742f
16 churn none mem=934aae74464a snap=9b646fe9742f
17 acquire 1.3@root/a+4 mem=9eaf27ebad59 snap=f9aa3ea6b356
18 cancel done 0/0/0 mem=9eaf27ebad59 snap=0d8ce4cfe6f2
19 line da01ce525c5f mem=9eaf27ebad59 snap=0d8ce4cfe6f2
20 acquire 1.4@root/a+3 mem=637d1d4a9422 snap=1f61c9bb242e
21 shrink 1.1 done 0/0/0 mem=637d1d4a9422 snap=7255f6696902
22 acquire 1.5@root/a+2 mem=26a7d0062f6a snap=1379440bbc49
23 extend 1.5 done 0/0/0 mem=ab6d8b5e0bdb snap=bb3a0c525e2f
24 preview none-waiting mem=ab6d8b5e0bdb snap=bb3a0c525e2f
25 acquire 1.6@root/b/a+1 mem=5193ebfda556 snap=9d612dc82755
26 acquire 1.7@root/b/a+2 mem=292ff34821e0 snap=2fb9c61b036d
27 acquire 1.8@root/a+4 mem=08e0ca74adc0 snap=32519d35d535
28 admit 1.9@root/a+3 mem=5e24acdfcaf6 snap=b2c969d63bf5
29 acquire 1.10@root/a+2 mem=55671446753d snap=3731bcfd9ac7
30 admit 1.11@root/b/a+2 mem=39517566b652 snap=822917776dfc
31 acquire none-waiting mem=39517566b652 snap=822917776dfc
32 acquire none-waiting mem=39517566b652 snap=822917776dfc
33 complete 1.5 done 4/0/0 mem=39517566b652 snap=aab4d685d961
34 extend 1.2 done 0/0/0 mem=ff1a3d98c996 snap=791e72dd4f1d
35 acquire 1.12@root/a+4 mem=aae9e2620487 snap=18d13991ee3a
36 complete 1.6 done 3/2/0 mem=72586b4dd26f snap=2b805c614f8b
37 acquire 1.13@root/a+3 mem=e7b09cd880e6 snap=87aeb935e567
38 cancel done 0/0/0 mem=e7b09cd880e6 snap=c730c2228b5a
39 complete 1.7 done 2/0/0 mem=e7b09cd880e6 snap=64aa1f2a84b4
40 cancel done 0/0/0 mem=e7b09cd880e6 snap=a3d3dec56343
41 acquire 1.14@root/a+4 mem=aefe0c76ff91 snap=95dbdab662d5
42 extend 1.14 done 0/0/0 mem=b5ddd479c346 snap=1ea05f708627
43 acquire 1.15@root/b/a+2 mem=81f75419e061 snap=f6ae28b5a3c5
44 extend 1.12 done 0/0/0 mem=15ea5dc85fa5 snap=c00b11508c93
45 shrink 1.14 done 0/0/0 mem=15ea5dc85fa5 snap=c98b2b4e954a
46 complete 1.9 done 0/0/0 mem=15ea5dc85fa5 snap=898b4a75858f
47 complete 1.1 done 5/2/0 mem=7d9c58e06f0c snap=bc4e2a1941be
48 complete 1.15 done 6/4/0 mem=cb1c86597e5a snap=2484f416b82a
49 churn none mem=cb1c86597e5a snap=2484f416b82a
50 acquire 1.16@root/a+4 mem=94e32df175ff snap=b944ad00f305
51 restart 2 (99) mem=94e32df175ff snap=a1f8744dbbdb
52 acquire 2.0@root/b/a+2 mem=3b00228320ce snap=a4f8fba4c514
53 line 75643819bb2f mem=3b00228320ce snap=a4f8fba4c514
54 extend 2.0 done 0/0/0 mem=06e2cc12d49d snap=3998126b02d0
55 acquire 2.1@root/b/a+4 mem=4c080ced0061 snap=d66b8d97ed4c
56 churn none mem=4c080ced0061 snap=d66b8d97ed4c
57 complete 1.8 done 0/0/0 mem=4c080ced0061 snap=39a635acaa04
58 preview root/a,root/a,root/a mem=4c080ced0061 snap=39a635acaa04
59 complete 2.1 done 5/1/0 mem=d0609d8b040a snap=58339272f7b5
60 acquire 2.2@root/b/a+4 mem=860369bbabd5 snap=541c42e05959
61 acquire 2.3@root/b/a+4 mem=debf03170bdc snap=bcac2af2eb29
62 complete 1.14 done 5/3/0 mem=542a68102f8a snap=d4285b66440f
63 restart 3 (98) mem=542a68102f8a snap=9006b6375d8f
64 shrink 1.4 done 0/0/0 mem=542a68102f8a snap=b3499a9d2bb7
65 extend 2.2 done 0/0/0 mem=107667cf801e snap=6f32fb684e32
66 acquire 3.0@root/a+4 mem=050e9a063b0c snap=43cb19ab5dfb
67 complete 2.2 done 4/0/0 mem=050e9a063b0c snap=eb9308fa14b8
68 line 949cd2b9b416 mem=050e9a063b0c snap=eb9308fa14b8
69 complete 1.4 done 0/0/0 mem=050e9a063b0c snap=c6da38ad014e
70 preview root/a,root/a,root/a mem=050e9a063b0c snap=c6da38ad014e
71 acquire 3.1@root/a+3 mem=12f6dab8f658 snap=f0426bd26ef8
72 acquire 3.2@root/b/a+4 mem=7c5454d51e5e snap=282abdd45004
73 cancel done 0/0/0 mem=7c5454d51e5e snap=78a23188d94d
74 acquire none-waiting mem=7c5454d51e5e snap=78a23188d94d
75 complete 1.12 done 4/0/0 mem=7c5454d51e5e snap=f250d5c71d4b
76 acquire none-waiting mem=7c5454d51e5e snap=f250d5c71d4b
77 shrink 2.0 done 0/0/0 mem=7c5454d51e5e snap=5b7cbb2922b2
78 churn none mem=7c5454d51e5e snap=5b7cbb2922b2
79 cancel done 0/0/0 mem=7c5454d51e5e snap=330efa62438f
80 reload applied=2 refusals=0 mem=7c5454d51e5e snap=db6da92667e1
81 acquire 3.3@root/a+3 mem=451817017f3d snap=3d56513cb107
82 restart 4 (96) mem=451817017f3d snap=9f1c5e13e0c5
83 acquire 4.0@root/b/a+2 mem=09fc2218bb50 snap=838fd2cde4cb
84 acquire 4.1@root/a+2 mem=dce7568b799f snap=7de74bfcbfe3
85 extend 1.10 done 0/0/0 mem=9b9b8c5511ca snap=fae13cfa5f2e
86 complete 1.10 done 6/1/0 mem=a4217bc047a3 snap=947f64f81a2e
87 acquire 4.2@root/b/i+4 mem=48c4de5a7166 snap=d446e023b7ec
88 admit 4.3@root/b/i+1 mem=e6a2d7791851 snap=3da61c2a44e1
89 shrink 4.1 done 0/0/0 mem=e6a2d7791851 snap=e1ad24f2d2ee
90 acquire 4.4@root/b/a+4 mem=3754f6bbd5e5 snap=2509ecc6dbc6
91 restart 5 (96) mem=3754f6bbd5e5 snap=3f3bacc4cd59
92 complete 3.3 done 5/2/0 mem=b02391490729 snap=ef0515aabc7e
93 admit 5.0@root/a+3 mem=1e2c1428e0d7 snap=ecdd3eb2df24
94 acquire 5.1@root/a+4 mem=57c59cb9a67c snap=474f66131222
95 acquire 5.2@root/a+3 mem=0525e6ad094d snap=0439ab835eb6
96 acquire 5.3@root/a+4 mem=e15208445102 snap=19f18b8d8071
97 preview root/a,root/b/i,root/b/i mem=e15208445102 snap=19f18b8d8071
98 shrink 3.0 done 0/0/0 mem=e15208445102 snap=dd652d81ef78
99 complete 4.0 done 6/4/0 mem=f7f104673958 snap=9cd282fcb5af
    """,
    """
0 attach y@b applied=2 mem=8c132552e765 snap=aaf5ab8373ff
1 acquire 0.0@root/f/h+2 mem=b6eacf65b649 snap=f0e1bdbd8a42
2 line f2da21447087 mem=b6eacf65b649 snap=f0e1bdbd8a42
3 admit 0.1@root/a+3 mem=70abd2301e44 snap=44c49dcb3b1e
4 complete 0.0 done 6/4/0 mem=c4482b163b17 snap=16e392f06529
5 acquire 0.2@root/d/a+2 mem=6c11a9a88f80 snap=702d0a88eae0
6 reload applied=2 refusals=0 mem=6c11a9a88f80 snap=65218e7ef46c
7 complete 0.1 done 0/0/0 mem=6c11a9a88f80 snap=3ba94b41840d
8 complete 0.2 done 2/0/0 mem=6c11a9a88f80 snap=1d54306fbc3c
9 restart 1 (96) mem=6c11a9a88f80 snap=e28860d6254a
10 acquire 1.0@root/c+2 mem=3389edb9dbe0 snap=ffa5e0ccd33f
11 complete 1.0 done 5/3/0 mem=449f630b57a8 snap=1deb239ceac5
12 acquire 1.1@root/a+4 mem=d0b23fe870a5 snap=9f31e4ef769f
13 acquire 1.2@root/h+2 mem=aa26301dc617 snap=852cfdbe0455
14 attach x@b applied=2 mem=aa26301dc617 snap=0fdd55421ffb
15 acquire 1.3@root/g+1 mem=709e605c2ce6 snap=4b965426c654
16 extend 1.3 done 0/0/0 mem=7fc55435abd9 snap=03a4708d8770
17 acquire 1.4@root/d/a+3 mem=65bfc9c0b709 snap=572fd1d464b2
18 complete 1.1 done 4/0/0 mem=65bfc9c0b709 snap=b31bac7edd73
19 admit 1.5@root/f/c+2 mem=250259b77583 snap=47a70a821256
20 reload applied=4 refusals=0 mem=26235572e961 snap=5ee73b7c5aa3
21 complete 1.2 done 5/3/0 mem=baa508b3505a snap=22610898239c
22 preview root/b/!x,root/a,root/f/g,root/a mem=baa508b3505a snap=22610898239c
23 complete 1.3 done 5/3/0 mem=6469e68992fd snap=1240d83b4c56
24 reload applied=6 refusals=0 mem=6469e68992fd snap=ddbe81518a0a
25 admit 1.6@root/a+2 mem=da65993b64eb snap=4ce0927fcd97
26 admit 1.7@root/a+2 mem=be83daed577f snap=c572ffc5c906
27 preview root/b/!x,root/f/d mem=be83daed577f snap=c572ffc5c906
28 acquire 1.8@root/e+2 mem=623ef538f028 snap=68752d9be0c9
29 line 43f4cc16124c mem=623ef538f028 snap=68752d9be0c9
30 acquire 1.9@root/b/!x+2 mem=76f199953f78 snap=12b90acdb0a4
31 acquire 1.10@root/f/f+4 mem=57cc67c3b46f snap=e6d99e8ae52d
32 complete 1.7 done 4/2/0 mem=ee6ba23a130b snap=6bbd04b670b2
33 acquire 1.11@root/f/a+1 mem=b47922a7e5b4 snap=e675a9dc3f68
34 cancel done 0/0/0 mem=b47922a7e5b4 snap=be90966239dd
35 shrink 1.10 done 0/0/0 mem=b47922a7e5b4 snap=fd2d24b5fd30
36 acquire 1.12@root/f/h+3 mem=20e1c74c5e10 snap=44e468f6a36d
37 complete 1.6 done 2/0/0 mem=20e1c74c5e10 snap=c6a3feac78d2
38 admit 1.13@root/f/f+1 mem=23ad9afeab66 snap=1d6c71e7f055
39 complete 1.12 done 0/0/0 mem=23ad9afeab66 snap=169a55af78c2
40 complete 1.11 done 4/3/0 mem=4bd03d8364c2 snap=986ebf110116
41 acquire 1.14@root/b/!x+4 mem=f6a5909beb32 snap=195c341b1fe9
42 complete 1.10 done 4/1/0 mem=037a7841f4ef snap=17dd055b9e7e
43 restart 2 (98) mem=037a7841f4ef snap=6b5f10cd5aa7
44 attach y@b applied=0 mem=037a7841f4ef snap=6b5f10cd5aa7
45 complete 1.5 done 1/0/0 mem=037a7841f4ef snap=269cc624b260
46 complete 1.14 done 6/2/0 mem=1a954b7ea9eb snap=0e7d6ff0d8b4
47 complete 1.13 done 0/0/0 mem=1a954b7ea9eb snap=915a2cb94b5e
48 complete 1.4 done 4/1/0 mem=10318fb440e3 snap=f1ac5de639a5
49 acquire 2.0@root/e+2 mem=689c5cdd074b snap=f6e57898d76d
50 preview root/a mem=689c5cdd074b snap=f6e57898d76d
51 acquire 2.1@root/a+4 mem=ecfa14ea4607 snap=58b53fc3c186
52 acquire 2.2@root/e+3 mem=01763f3a271d snap=ad4a896c164d
53 reload applied=2 refusals=0 mem=65f08617e708 snap=d3f378d1b469
54 reload applied=8 refusals=0 mem=d15b849c3fbc snap=d61135ddbfd0
55 acquire 2.3@root/d/a+1 mem=5d1da9b2c67b snap=c518b80267b6
56 cancel done 0/0/0 mem=5d1da9b2c67b snap=d159149d7f29
57 acquire 2.4@root/f/d+2 mem=73def74e44f7 snap=a71a29662d88
58 acquire 2.5@root/f/c+4 mem=fd14478549d8 snap=64a51d0f237f
59 complete 2.4 done 3/1/0 mem=918c9df2604f snap=2bb4d5b7b48d
60 line 480eecdf2366 mem=918c9df2604f snap=2bb4d5b7b48d
61 complete 2.1 done 4/0/0 mem=918c9df2604f snap=f5a3fea0cee1
62 acquire 2.6@root/d/a+3 mem=4ef7d2f556fa snap=0305e2a7b95b
63 acquire 2.7@root/e+3 mem=3fe86213252d snap=27e73727cfe0
64 attach y@f/b applied=2 mem=3fe86213252d snap=151fbbb19dbe
65 complete 2.6 done 6/3/0 mem=7635933aac3a snap=5fecd5098027
66 complete 1.9 done 2/0/0 mem=7635933aac3a snap=c758fcb8b429
67 acquire 2.8@root/f/g+4 mem=7dd99a34e5c2 snap=0894bf1bfb14
68 complete 2.2 done 1/0/0 mem=7dd99a34e5c2 snap=19abb27f3e93
69 complete 2.8 done 2/0/0 mem=7dd99a34e5c2 snap=e92f762ec28a
70 acquire 2.9@root/h+1 mem=2d2aa35d4b0c snap=36f79b65fe5f
71 complete 2.3 done 5/4/0 mem=d1bc830fffe0 snap=a1ca2744f536
72 complete 2.7 done 3/0/0 mem=d1bc830fffe0 snap=4b70c69cd720
73 acquire 2.10@root/f/d+4 mem=22465a6c48fd snap=72ec410aee4c
74 acquire 2.11@root/h+3 mem=f9bd9725a0ea snap=acf4d0e19a35
75 extend 2.9 done 0/0/0 mem=c9cb75939fb0 snap=24c8fd8d146e
76 acquire 2.12@root/d/a+1 mem=a6a6feb5b693 snap=6265a26657a2
77 acquire 2.13@root/f/i+3 mem=10c0e1829702 snap=6fc43e0b9901
78 acquire 2.14@root/d/a+4 mem=970614e8eaae snap=b2b9fa38eca8
79 cancel done 0/0/0 mem=970614e8eaae snap=54a2450ec4b4
80 acquire 2.15@root/f/b/h+2 mem=e754abf290ff snap=9bbe8b8e54cf
81 shrink 2.14 done 0/0/0 mem=e754abf290ff snap=2e629d93f4b8
82 acquire 2.16@root/h+4 mem=6f6d660fc854 snap=f8c11ad11b05
83 cancel done 0/0/0 mem=6f6d660fc854 snap=95a203f86f93
84 extend 2.15 done 0/0/0 mem=e53daf491d33 snap=215669ffb87d
85 acquire 2.17@root/h+3 mem=0f165bb5a3a6 snap=4e0dab430cfa
86 attach x@f/b applied=2 mem=0f165bb5a3a6 snap=7ed022111589
87 detach x@f/b applied=2 mem=0f165bb5a3a6 snap=60b603fa49d4
88 restart 3 (96) mem=0f165bb5a3a6 snap=1dbcb115cf30
89 admit 3.0@root/d/a+2 mem=56d072b4fe25 snap=8e45948de9ed
90 complete 2.16 done 2/0/0 mem=56d072b4fe25 snap=6e74e12fbf36
91 acquire 3.1@root/d/a+3 mem=9a3e2100488f snap=0c89e1daa7be
92 acquire 3.2@root/g+1 mem=f9fee0d7fc5d snap=9627b2dcaaff
93 complete 2.5 done 2/0/0 mem=f9fee0d7fc5d snap=4b706ef7418d
94 acquire 3.3@root/c+3 mem=ecd6b5cdac9c snap=f3cc64a1cf45
95 admit 3.4@root/b/a+2 mem=d2ef78829b09 snap=0d50bfbe929c
96 complete 3.2 done 4/3/0 mem=3c3f1751c1ab snap=df4ed2a99214
97 acquire 3.5@root/f/g+3 mem=1dbb0794ccd4 snap=1d614a40ede1
98 preview root/d/a,root/f/e mem=1dbb0794ccd4 snap=1d614a40ede1
99 acquire 3.6@root/d/a+4 mem=abbda3ab6dad snap=046611ea1aac
    """,
    """
0 restart 1 (96) mem=8c132552e765 snap=10878f3fcc4d
1 acquire 1.0@root/a/a/f+3 mem=4ea7c2d68c13 snap=e4b54ce92918
2 complete 1.0 done 3/0/0 mem=4ea7c2d68c13 snap=f6e3d926c2c7
3 acquire 1.1@root/b/b+3 mem=897f5621c74e snap=3462934c2d90
4 shrink 1.1 done 0/0/0 mem=897f5621c74e snap=b02d343b74fd
5 reload applied=2 refusals=0 mem=3b59ca2f75cf snap=b68418a60142
6 cancel done 0/0/0 mem=3b59ca2f75cf snap=485831e951c9
7 acquire 1.2@root/b/a+3 mem=dedde6f1a382 snap=c33ffa4408a4
8 acquire 1.3@root/a/a/h+3 mem=68a1b733d029 snap=e67851641d2c
9 acquire 1.4@root/a/a/a+1 mem=9a32d0a16f5e snap=b9e17009db3a
10 acquire 1.5@root/a/a/c+1 mem=1d89aed3a097 snap=6a492da6abda
11 line a3dc28b26f98 mem=1d89aed3a097 snap=6a492da6abda
12 acquire 1.6@root/a/a/h+1 mem=8594b4f7f730 snap=936970371958
13 restart 2 (98) mem=8594b4f7f730 snap=8e6e77ee5713
14 complete 1.2 done 1/0/0 mem=8594b4f7f730 snap=d7d5b8dcc319
15 admit 2.0@root/a/a/h+1 mem=f0ee2220e02a snap=9ba5446a4fec
16 cancel done 0/0/0 mem=f0ee2220e02a snap=fc333aaa6d25
17 admit 2.1@root/a/a/a+1 mem=6bd9b5880690 snap=6adfd643cd46
18 complete 1.4 done 2/1/0 mem=676a1b4ddf59 snap=df80be392f08
19 complete 1.3 done 5/2/0 mem=0e38e3b177a4 snap=54edaf8768c1
20 restart 3 (96) mem=0e38e3b177a4 snap=9d561552bd9a
21 preview root/a/a/f,root/a/a/f mem=0e38e3b177a4 snap=9d561552bd9a
22 complete 2.1 done 4/3/0 mem=13bf88ff3bd6 snap=e76758667d99
23 cancel done 0/0/0 mem=13bf88ff3bd6 snap=e0444f478325
24 acquire 3.0@root/a/a/f+4 mem=b5e6fb21aba8 snap=785bb83d3222
25 complete 3.0 done 6/2/0 mem=3bb1ab49426b snap=19abb3c16736
26 restart 4 (99) mem=3bb1ab49426b snap=3c369a8739d7
27 admit 4.0@root/a/a/f+2 mem=7c23bc4bb757 snap=0913f39339b7
28 acquire 4.1@root/a/a/h+3 mem=80b0b891ac1e snap=ab6215904733
29 extend 4.0 done 0/0/0 mem=04ec44e2ca81 snap=2bb99d6bed2d
30 shrink 4.1 done 0/0/0 mem=04ec44e2ca81 snap=b1010b867814
31 acquire 4.2@root/b/b+1 mem=84fa424f6ae4 snap=b42cd67bcd18
32 acquire 4.3@root/b/b+2 mem=bdb9d501a283 snap=925d9df83f91
33 acquire 4.4@root/a/a/f+2 mem=4fc725dc9ded snap=6588b72f2bb7
34 acquire 4.5@root/b/b+2 mem=4d3595f6bc1f snap=dde343789971
35 acquire 4.6@root/b/b+2 mem=214eb57bd81c snap=d2cdea00f282
36 complete 2.0 done 3/2/0 mem=c8fe1d1d57a5 snap=9b36acd1f4ac
37 extend 4.5 done 0/0/0 mem=35a974c3287e snap=c03b059dfd2a
38 acquire 4.7@root/b/b+3 mem=3dc55bebe830 snap=40d4cc75919e
39 line e4de4c515fa8 mem=3dc55bebe830 snap=40d4cc75919e
40 acquire 4.8@root/b/a+3 mem=a6c682850457 snap=10ecda9cc29d
41 restart 5 (99) mem=a6c682850457 snap=320ac5d21625
42 acquire 5.0@root/b/a+3 mem=cd0d186ce20a snap=baf5f9a080eb
43 admit 5.1@root/b/b+2 mem=695ba3676d89 snap=424084dac6b3
44 acquire 5.2@root/a/a/d+4 mem=fd99f2f85ed6 snap=98fee729273c
45 acquire 5.3@root/b/a+3 mem=57e4d7f9067a snap=654275a4fbbd
46 acquire 5.4@root/a/a/h+1 mem=8d169eb1e8ee snap=84df93cc08c3
47 complete 4.3 done 2/0/0 mem=8d169eb1e8ee snap=f21f62be3125
48 acquire 5.5@root/a/a/f+4 mem=ca5ceae4dd77 snap=09bbbe21bc24
49 preview root/b/b mem=ca5ceae4dd77 snap=09bbbe21bc24
50 cancel done 0/0/0 mem=ca5ceae4dd77 snap=de20c3b72dd0
51 acquire 5.6@root/a/a/h+3 mem=9d4dc3e14563 snap=ecf4ef1c2066
52 cancel done 0/0/0 mem=9d4dc3e14563 snap=a16e0ac38bb0
53 shrink 5.3 done 0/0/0 mem=9d4dc3e14563 snap=0f8652b0402b
54 preview root/b/b mem=9d4dc3e14563 snap=0f8652b0402b
55 acquire 5.7@root/a/a/e+3 mem=1138e6ca66de snap=2e0c502d70d7
56 acquire 5.8@root/a/a/h+4 mem=7e0d6d2dc6b7 snap=1d3efb7b116b
57 acquire 5.9@root/a/a/h+4 mem=4579cdd3b1e4 snap=d1b326d3bfa4
58 admit 5.10@root/a/a/c+1 mem=39db76127fb1 snap=8414e1d37301
59 complete 4.2 done 0/0/0 mem=39db76127fb1 snap=cb76a27fc3cb
60 admit 5.11@root/a/a/c+1 mem=2a453a2df0e1 snap=caf13ffdaf68
61 cancel done 0/0/0 mem=2a453a2df0e1 snap=16ec06254ff1
62 acquire 5.12@root/a/a/c+2 mem=12ac287199af snap=46195361df4d
63 shrink 4.4 done 0/0/0 mem=12ac287199af snap=120363d6db83
64 preview root/a/a/a,root/a/a/a,root/a/a/c,root/a/a/f mem=12ac287199af snap=120363d6db83
65 complete 5.3 done 5/3/0 mem=dde2745d664e snap=fdd9461b2a08
66 acquire 5.13@root/b/a+3 mem=2ca83f512fbe snap=5790c7b27465
67 acquire 5.14@root/b/b+2 mem=36301d72e95f snap=8b533f137dd6
68 acquire 5.15@root/b/b+3 mem=2c1105066708 snap=12577212bf0f
69 reload applied=4 refusals=0 mem=2c1105066708 snap=c3aacfabf3ce
70 complete 5.4 done 4/3/0 mem=296694091020 snap=603a6d34fd68
71 line 9d7e7f872787 mem=296694091020 snap=603a6d34fd68
72 admit 5.16@root/a/a/c+3 mem=c57becea54d1 snap=0362ccc0dd92
73 shrink 5.14 done 0/0/0 mem=c57becea54d1 snap=8e018cda3cdc
74 line 687c1fa19d55 mem=c57becea54d1 snap=8e018cda3cdc
75 complete 4.7 done 1/0/0 mem=c57becea54d1 snap=caba09be475b
76 shrink 5.7 done 0/0/0 mem=c57becea54d1 snap=c468d48fa6ec
77 reload applied=2 refusals=0 mem=c57becea54d1 snap=c7acaaf8a880
78 acquire 5.17@root/b/b+4 mem=ca3792cb4dff snap=8e9fab3f6395
79 complete 4.5 done 2/0/0 mem=ca3792cb4dff snap=145f2468c736
80 attach x@a/a applied=2 mem=ca3792cb4dff snap=35de64bbda60
81 acquire 5.18@root/b/b+4 mem=e646cac74d97 snap=8b82f4a90a7f
82 acquire 5.19@root/a/h+1 mem=3fe302e6b4dd snap=fd0c5b9f0f3f
83 line 37efd4356624 mem=3fe302e6b4dd snap=fd0c5b9f0f3f
84 restart 6 (96) mem=3fe302e6b4dd snap=73d1665020d2
85 shrink 5.17 done 0/0/0 mem=3fe302e6b4dd snap=97f3c4f44d08
86 complete 5.15 done 6/3/0 mem=3c24d7a04e74 snap=8590d8698c50
87 acquire 6.0@root/a/a/e+3 mem=f51d7699db1c snap=154b87d844b7
88 acquire 6.1@root/a/h+3 mem=50d09bd80e40 snap=bd1765601304
89 acquire 6.2@root/a/h+4 mem=830876b393c1 snap=44fbf48f0028
90 detach x@a/a applied=2 mem=c2a41ace8b15 snap=3ec13b1939e1
91 complete 5.18 done 3/0/0 mem=c2a41ace8b15 snap=1b5c288cbcb9
92 acquire 6.3@root/a/a/b+2 mem=db4262abb144 snap=34ee93845391
93 acquire 6.4@root/a/a/b+4 mem=b17acaa3cf7b snap=626406c3686d
94 attach z@a/a applied=2 mem=b17acaa3cf7b snap=ef0b8a34ceb2
95 acquire 6.5@root/b/a+3 mem=2805d041b871 snap=20bf9fc2cf84
96 complete 6.2 done 6/2/0 mem=1aafa4dd9a21 snap=07c26b2d4d67
97 acquire 6.6@root/b/a+2 mem=8f3203e9f342 snap=52426d4dcd9f
98 cancel done 0/0/0 mem=8f3203e9f342 snap=ec0f63fedc9f
99 complete 4.0 done 4/1/0 mem=46f21cee0a1e snap=68450843fae1
    """,
    """
0 acquire 0.0@root/a/a/a+1 mem=5f7d9a332f05 snap=66d4dd066578
1 acquire 0.1@root/b/b+3 mem=a1bf8d3cead9 snap=e424a0688f09
2 complete 0.0 done 1/0/0 mem=a1bf8d3cead9 snap=27eb42db8b52
3 acquire 0.2@root/b/a/a+4 mem=694099c7a716 snap=b23df4540a7c
4 attach y@b applied=2 mem=694099c7a716 snap=1b38f8c09d74
5 acquire 0.3@root/a/a/a+3 mem=f03c588c2bbb snap=e872285f9470
6 reload applied=2 refusals=0 mem=f03c588c2bbb snap=b9fff456074d
7 complete 0.1 done 5/2/0 mem=521614cf7832 snap=00f6d78aee4f
8 acquire 0.4@root/a/a/a+2 mem=4dd37ec7f162 snap=4d52dfc226ac
9 acquire 0.5@root/b/!y+3 mem=10600a6f0662 snap=0d6f677b7693
10 acquire 0.6@root/b/a/a+3 mem=94837dbe8d2f snap=be8a15019867
11 preview root/a/b mem=94837dbe8d2f snap=be8a15019867
12 reload applied=6 refusals=0 mem=94837dbe8d2f snap=60ac172f9809
13 reload applied=5 refusals=0 mem=94837dbe8d2f snap=05a3442f383c
14 acquire 0.7@root/b/b+2 mem=0e50580db3b1 snap=f7d44d1e62a9
15 acquire 0.8@root/a/b+3 mem=6cf0bbd5146d snap=301c467da6b3
16 restart 1 (96) mem=6cf0bbd5146d snap=20afc6cd70c6
17 attach x@b applied=2 mem=6cf0bbd5146d snap=3bf9d8fa7d2c
18 cancel done 0/0/0 mem=6cf0bbd5146d snap=2ee5f6f88ddd
19 acquire 1.0@root/b/a/a+3 mem=66e077c3793f snap=012b60a28277
20 complete 0.7 done 4/2/0 mem=19101897abc1 snap=b042a667387f
21 attach x@b/a applied=2 mem=19101897abc1 snap=d1a4a68b0abd
22 detach y@b applied=1 mem=19101897abc1 snap=e7f8cdac6a0b
23 acquire 1.1@root/a/i+3 mem=2e2a27c3e66f snap=0c34c6358a0b
24 acquire 1.2@root/a/i+3 mem=946f4d5032aa snap=387daa2eed82
25 acquire 1.3@root/a/i+2 mem=8462ae4c5576 snap=606735ce61e0
26 admit 1.4@root/a/i+1 mem=bc8bd361852d snap=366cc984f4ec
27 preview root/a/i mem=bc8bd361852d snap=366cc984f4ec
28 preview root/a/i,root/a/f mem=bc8bd361852d snap=366cc984f4ec
29 complete 0.5 done 5/2/0 mem=6523c761e46c snap=683cdddd0be2
30 attach z@b/a applied=2 mem=6523c761e46c snap=cfc052d438ac
31 reload applied=1 refusals=0 mem=ad14f52a6704 snap=5b1dd24ad5e9
32 acquire 1.5@root/a/b+3 mem=c6fcdc96ef92 snap=8d6b63301ecc
33 complete 0.2 done 6/2/0 mem=3591659f0407 snap=f2ac47534d2a
34 shrink 1.2 done 0/0/0 mem=3591659f0407 snap=004d07afc708
35 preview root/b/a/!z mem=3591659f0407 snap=004d07afc708
36 extend 0.8 done 0/0/0 mem=ecf1b126b1de snap=ec272ce2f425
37 cancel done 0/0/0 mem=ecf1b126b1de snap=2be5d4afd62e
38 reload applied=11 refusals=2 mem=91c4d412864a snap=076566e22450
39 complete 1.1 done 4/1/0 mem=97cf9a8ddbb2 snap=13c2f106a097
40 complete 0.4 done 0/0/0 mem=97cf9a8ddbb2 snap=e1bcde765dee
41 complete 1.5 done 2/0/0 mem=97cf9a8ddbb2 snap=4a55a38cd9b8
42 restart 2 (99) mem=97cf9a8ddbb2 snap=fd497a7aac7f
43 acquire 2.0@root/a/f+3 mem=d47854d72d2d snap=184e77ceb7d8
44 extend 1.4 done 0/0/0 mem=c330ec6e78c7 snap=2e58819e8d63
45 admit 2.1@root/a/b+3 mem=02a0c7acc3de snap=bbe970605720
46 acquire 2.2@root/a/i+4 mem=7a1db911b7e9 snap=4c0816ec3036
47 line 6e77af5c9506 mem=7a1db911b7e9 snap=4c0816ec3036
48 cancel done 0/0/0 mem=7a1db911b7e9 snap=7abc3071277f
49 complete 0.8 done 6/0/0 mem=7a1db911b7e9 snap=0a41501232e6
50 complete 1.4 done 5/3/0 mem=b9686526124f snap=69acec6efd37
51 complete 2.0 done 6/3/0 mem=5a3977bf9b18 snap=e3c51f1eecaa
52 cancel done 0/0/0 mem=5a3977bf9b18 snap=6d8c9beaac74
53 line 0a99ff28a76c mem=5a3977bf9b18 snap=6d8c9beaac74
54 restart 3 (99) mem=5a3977bf9b18 snap=d2a88e7ec96e
55 acquire 3.0@root/b/!x+3 mem=d4ef0505958e snap=f63bcd810b28
56 attach z@b applied=2 mem=d4ef0505958e snap=1adc2d0bfc78
57 acquire 3.1@root/b/!z+4 mem=663fa069442c snap=7e66622b59cd
58 cancel done 0/0/0 mem=663fa069442c snap=492d03409b30
59 reload applied=0 refusals=3 mem=663fa069442c snap=8390f5aecc3f
60 cancel done 0/0/0 mem=663fa069442c snap=76a22c3f3b46
61 attach x@b applied=0 mem=663fa069442c snap=76a22c3f3b46
62 cancel done 0/0/0 mem=663fa069442c snap=b22f73a291f6
63 preview root/b/b,root/a/f mem=663fa069442c snap=b22f73a291f6
64 acquire 3.2@root/b/b+4 mem=2710852787ee snap=9c47b5491cd7
65 cancel done 0/0/0 mem=2710852787ee snap=dde4ad7fbfd0
66 cancel done 0/0/0 mem=2710852787ee snap=3463d5a8e719
67 acquire 3.3@root/b/b+3 mem=f93f1b4c2ad9 snap=de64ada84900
68 preview root/b/b,root/a/a/a mem=f93f1b4c2ad9 snap=de64ada84900
69 acquire 3.4@root/a/a/a+1 mem=dac921a28433 snap=7a459db3a71d
70 admit 3.5@root/a/a/a+2 mem=512e995a3100 snap=84e6cbeee483
71 detach x@b applied=2 mem=d1214e826b5a snap=3c889c6e5806
72 acquire 3.6@root/a/i+2 mem=733e699bd2a7 snap=2d1de01c760b
73 acquire 3.7@root/b/b+3 mem=193c15f6772c snap=67fb750b8d30
74 acquire 3.8@root/a/b+1 mem=eda8e350b320 snap=0bce3e6ec7a1
75 preview root/a/b,root/a/a/a,root/a/a/a mem=eda8e350b320 snap=0bce3e6ec7a1
76 complete 3.7 done 2/0/0 mem=eda8e350b320 snap=e214e39e47b0
77 shrink 3.5 done 0/0/0 mem=eda8e350b320 snap=37e50d1d1ccf
78 complete 3.6 done 4/2/0 mem=3eed92018c56 snap=b2645b47ab5d
79 cancel done 0/0/0 mem=3eed92018c56 snap=d2e197fe8ac2
80 complete 3.8 done 1/0/0 mem=3eed92018c56 snap=182a49a49197
81 acquire 3.9@root/b/b+1 mem=fe1293beae03 snap=7ac7562a987b
82 acquire 3.10@root/b/b+4 mem=15b4d9c8b2db snap=fb3cedce3400
83 acquire 3.11@root/b/b+1 mem=88137ab600ff snap=8e8cd5ad190b
84 acquire 3.12@root/b/b+4 mem=da9c25fe5e57 snap=e378134303a7
85 acquire 3.13@root/b/b+1 mem=2003ab75f683 snap=486cfc4b0eea
86 complete 3.12 done 2/0/0 mem=2003ab75f683 snap=c9fa4930879a
87 acquire 3.14@root/a/a/a+3 mem=9cc893c61e95 snap=3e96120570c1
88 cancel done 0/0/0 mem=9cc893c61e95 snap=b26556ef6e05
89 admit 3.15@root/b/b+2 mem=c8f50fbbcfc9 snap=7f5aa4df0bb9
90 line 3f5410eb9ec2 mem=c8f50fbbcfc9 snap=7f5aa4df0bb9
91 acquire 3.16@root/a/b+1 mem=00997dbbf19f snap=8ecb20e62e50
92 reload applied=9 refusals=0 mem=f4a45ed0aae9 snap=df364f14f707
93 complete 3.14 done 5/2/0 mem=e8f047c4c3e4 snap=dadb5c887d67
94 complete 3.11 done 5/4/0 mem=732eedc7b2cf snap=301fa9cbc6b3
95 acquire 3.17@root/a/b+2 mem=f27e3cab1f37 snap=ba204fbca291
96 cancel done 0/0/0 mem=f27e3cab1f37 snap=b13f1055007f
97 acquire 3.18@root/a/b+1 mem=f2edd8b507fb snap=426bf955bc28
98 complete 3.10 done 3/0/0 mem=f2edd8b507fb snap=34ccd64f4ece
99 acquire 3.19@root/a/f+1 mem=249b0043bb05 snap=dda96ea4c31f
    """,
    """
0 admit 0.0@root/e/c+1 mem=c11fb6adf29b snap=e8c157c375ef
1 acquire 0.1@root/e/a+3 mem=cb0b9d03d64b snap=0c16003be2b4
2 acquire 0.2@root/b+1 mem=dc95a7bba154 snap=0fe70a4433e5
3 complete 0.2 done 2/1/0 mem=8e2ceebc6498 snap=be43616cdb05
4 complete 0.0 done 2/1/0 mem=7ccc0f7ec818 snap=a861e7a3e964
5 churn none mem=7ccc0f7ec818 snap=a861e7a3e964
6 shrink 0.1 done 0/0/0 mem=7ccc0f7ec818 snap=a7c5dfb517c5
7 complete 0.1 done 0/0/0 mem=7ccc0f7ec818 snap=fc422dfeb0c6
8 acquire 0.3@root/e/b+2 mem=8e9a4239ed8a snap=5c15e6ba8899
9 acquire 0.4@root/a+2 mem=61c3c407ebe0 snap=3d9f5dd24633
10 acquire 0.5@root/e/a+4 mem=5a1e819453e9 snap=449855e1baea
11 complete 0.4 done 1/0/0 mem=5a1e819453e9 snap=c46c571ce620
12 churn none mem=5a1e819453e9 snap=c46c571ce620
13 acquire 0.6@root/c+3 mem=bfa14e7a7d4a snap=207df51811be
14 complete 0.5 done 5/1/0 mem=fd44179565a2 snap=6218fc723fb6
15 acquire 0.7@root/b+1 mem=5751f83195b9 snap=aa8a2570ea3b
16 admit 0.8@root/c+1 mem=e10c5924ecb1 snap=0e0f90897182
17 churn none mem=e10c5924ecb1 snap=0e0f90897182
18 reload applied=6 refusals=2 mem=17b23fcb1ba1 snap=3af01b3f5bc5
19 cancel done 0/0/0 mem=17b23fcb1ba1 snap=8668194d1892
20 churn none mem=17b23fcb1ba1 snap=8668194d1892
21 acquire 0.9@root/c+3 mem=52711c276cbe snap=4a6764287006
22 cancel done 0/0/0 mem=52711c276cbe snap=084f048663d5
23 acquire 0.10@root/c+1 mem=6f960a0f6b6b snap=112abb654263
24 shrink 0.6 done 0/0/0 mem=6f960a0f6b6b snap=99f54709b268
25 reload applied=2 refusals=2 mem=6f960a0f6b6b snap=6ede408a643d
26 line 610390092681 mem=6f960a0f6b6b snap=6ede408a643d
27 acquire 0.11@root/a+4 mem=993e1a2ed28b snap=dbec74f5bc81
28 restart 1 (96) mem=993e1a2ed28b snap=1c2adff1f8bb
29 restart 2 (99) mem=993e1a2ed28b snap=9dc3b943f643
30 cancel done 0/0/0 mem=993e1a2ed28b snap=b00e7d62f1d9
31 extend 0.9 done 0/0/0 mem=8af4c2f88ff6 snap=f4946a31e093
32 acquire 2.0@root/d+3 mem=d494cc8ac758 snap=883e2bdc8d72
33 restart 3 (99) mem=d494cc8ac758 snap=167345fad82b
34 acquire 3.0@root/d+1 mem=8945f672f181 snap=08fe44ba2582
35 restart 4 (96) mem=8945f672f181 snap=4d9593bdb512
36 churn none mem=8945f672f181 snap=4d9593bdb512
37 cancel done 0/0/0 mem=8945f672f181 snap=37fad43c3119
38 complete 0.3 done 2/1/1 mem=8945f672f181 snap=599d3bd4d857
39 churn none mem=8945f672f181 snap=599d3bd4d857
40 complete 3.0 done 0/0/0 mem=8945f672f181 snap=403b0d41c391
41 admit 4.0@root/a+3 mem=63689f8f6832 snap=9ad8b1a6b68e
42 cancel done 0/0/0 mem=63689f8f6832 snap=0b30e26ee49b
43 restart 5 (99) mem=63689f8f6832 snap=1b8c1c87bce7
44 restart 6 (98) mem=63689f8f6832 snap=c02495d30af2
45 acquire 6.0@root/b+2 mem=1521065f94a9 snap=04369a577baa
46 admit 6.1@root/c+2 mem=5e6f6c0536bb snap=7b7ab33bd982
47 complete 2.0 done 3/0/0 mem=5e6f6c0536bb snap=98fad5651632
48 acquire 6.2@root/f+1 mem=ae549e66506c snap=2be92c3b4e87
49 acquire 6.3@root/f+4 mem=8e006cc9e204 snap=c3f589e7ddf0
50 complete 6.3 done 3/0/0 mem=8e006cc9e204 snap=bded1f491759
51 acquire 6.4@root/a+3 mem=fe709f1f4be5 snap=194049791fef
52 shrink 6.4 done 0/0/0 mem=fe709f1f4be5 snap=a13eb75bb059
53 restart 7 (99) mem=fe709f1f4be5 snap=19e3c7da9eb6
54 cancel done 0/0/0 mem=fe709f1f4be5 snap=8405ce2ca7a6
55 extend 0.6 done 0/0/0 mem=6495fd0f0634 snap=a865ff954317
56 reload applied=4 refusals=0 mem=f25d1448153c snap=59a64503330e
57 cancel done 0/0/0 mem=f25d1448153c snap=37eb188d2fc7
58 admit 7.0@root/i+2 mem=06fcec4d59f9 snap=5902bf0e4971
59 acquire 7.1@root/b+4 mem=5de9d7d76b57 snap=4506806bf4c9
60 acquire 7.2@root/d+2 mem=1c5bba2449d7 snap=0efd05d684b6
61 acquire 7.3@root/a+3 mem=0de98602ff3b snap=f8b0c9fd035d
62 acquire 7.4@root/i+2 mem=455d0ec92507 snap=a093772a754a
63 complete 6.2 done 3/2/0 mem=68fb9b17a7fd snap=b58314d7ee75
64 line d6604d3b683b mem=68fb9b17a7fd snap=b58314d7ee75
65 acquire 7.5@root/d+4 mem=e29de35a0dc3 snap=63d822195a7b
66 acquire 7.6@root/b+4 mem=51946570dfa2 snap=741053ced432
67 acquire 7.7@root/b+2 mem=43e00466d851 snap=1ea49ef15fe5
68 churn none mem=43e00466d851 snap=1ea49ef15fe5
69 extend 7.7 done 0/0/0 mem=02e373f37851 snap=70385fa77f8a
70 reload applied=4 refusals=0 mem=02e373f37851 snap=cb89c7858ae4
71 acquire 7.8@root/f+3 mem=730150c0c1e4 snap=630b72bdc68a
72 acquire 7.9@root/g+1 mem=d3ef2ca6e7de snap=4c16afdb89bd
73 acquire 7.10@root/c+3 mem=042d71044b03 snap=1fed89f9c8ea
74 acquire 7.11@root/c+4 mem=304f1898fe45 snap=5b29ba1a8fe7
75 acquire 7.12@root/i+3 mem=fda9b45b3b93 snap=51b9ad7089bd
76 acquire 7.13@root/g+3 mem=786bdd99b952 snap=90b5528a31e5
77 reload applied=2 refusals=0 mem=786bdd99b952 snap=062c28968a73
78 cancel done 0/0/0 mem=786bdd99b952 snap=a3bce49248cb
79 shrink 7.0 done 0/0/0 mem=786bdd99b952 snap=f31815ba6762
80 acquire 7.14@root/i+3 mem=0e1426c52d5c snap=d89563e584c7
81 churn none mem=0e1426c52d5c snap=d89563e584c7
82 reload applied=2 refusals=0 mem=0e1426c52d5c snap=ebd1761a1a71
83 complete 0.6 done 2/0/0 mem=0e1426c52d5c snap=e1f298482788
84 reload applied=0 refusals=0 mem=0e1426c52d5c snap=e1f298482788
85 acquire 7.15@root/a+4 mem=a58d4051011b snap=23038653bfbd
86 complete 0.9 done 6/1/0 mem=7ea87d45e3ff snap=b2f9cd9e02a8
87 acquire 7.16@root/g+1 mem=4439dfdb279b snap=df38bdcc250d
88 complete 7.7 done 1/0/0 mem=4439dfdb279b snap=72567890797b
89 acquire 7.17@root/c+4 mem=640068bccdff snap=482872e1f836
90 acquire 7.18@root/c+2 mem=d85eb1192718 snap=f2908df6a1ee
91 complete 7.13 done 2/0/0 mem=d85eb1192718 snap=485599e4d3e4
92 acquire 7.19@root/b+3 mem=fcdafe221758 snap=13e3f2654899
93 churn none mem=fcdafe221758 snap=13e3f2654899
94 restart 8 (97) mem=fcdafe221758 snap=6fbf27036537
95 acquire 8.0@root/a+1 mem=966dba708bdd snap=190183e2468a
96 admit 8.1@root/e+1 mem=c851ebf237eb snap=09367e0ff6f5
97 acquire 8.2@root/e+2 mem=52e02ee90163 snap=8858de912d1b
98 shrink 8.2 done 0/0/0 mem=52e02ee90163 snap=63188be053ba
99 shrink 7.2 done 0/0/0 mem=52e02ee90163 snap=53fbd0306af4
    """,
    """
0 reload applied=6 refusals=0 mem=8c132552e765 snap=63689e094f72
1 admit 0.0@root/a/a/f+1 mem=fa6e4ca380e1 snap=11c20357dad6
2 acquire 0.1@root/b+4 mem=d325f9404e01 snap=ba29bb265832
3 reload applied=6 refusals=0 mem=bf36c48437c3 snap=22c697749964
4 acquire 0.2@root/a/b+4 mem=f6206b741998 snap=d5eafb16795f
5 shrink 0.2 done 0/0/0 mem=f6206b741998 snap=369232f782cd
6 preview root/a/a/c mem=f6206b741998 snap=369232f782cd
7 acquire 0.3@root/a/a/e+3 mem=0277583ed2ad snap=731244e4349d
8 acquire 0.4@root/a/b+1 mem=5e2d755d8b8b snap=3f52c36a98b7
9 preview root/a/a/c,root/a/a/c,root/b,root/a/a/b mem=5e2d755d8b8b snap=3f52c36a98b7
10 acquire 0.5@root/a/a/c+1 mem=da0dd1392a0e snap=5e6b22b944c6
11 shrink 0.3 done 0/0/0 mem=da0dd1392a0e snap=8eaf6c6d898f
12 extend 0.4 done 0/0/0 mem=6983791b99ee snap=28795806194f
13 acquire 0.6@root/a/a/b+2 mem=a1e5234c4019 snap=739367e98045
14 churn none mem=a1e5234c4019 snap=739367e98045
15 complete 0.4 done 5/3/0 mem=347b7ad1bbf2 snap=6b33db41f442
16 complete 0.3 done 4/2/0 mem=0daa912c8a33 snap=a6bcb8f7ee5f
17 acquire 0.7@root/a/a/f+3 mem=2e4edc6c96c7 snap=343c36d67caa
18 churn none mem=2e4edc6c96c7 snap=343c36d67caa
19 admit 0.8@root/a/a/f+3 mem=4871e45eec09 snap=335e310d4571
20 cancel done 0/0/0 mem=4871e45eec09 snap=ba3f7ccb8aeb
21 complete 0.1 done 2/0/0 mem=4871e45eec09 snap=d268aee7bc10
22 cancel done 0/0/0 mem=4871e45eec09 snap=11584a400be6
23 shrink 0.2 done 0/0/0 mem=4871e45eec09 snap=85d8ea0c45b1
24 complete 0.0 done 1/0/0 mem=4871e45eec09 snap=c8df29b9bfd5
25 preview root/b,root/b mem=4871e45eec09 snap=c8df29b9bfd5
26 complete 0.8 done 4/1/0 mem=0054bbfbe931 snap=2bedaed3e443
27 acquire 0.9@root/a/a/b+3 mem=c703f5b31206 snap=ce53eda9e768
28 preview root/a/a/c mem=c703f5b31206 snap=ce53eda9e768
29 churn none mem=c703f5b31206 snap=ce53eda9e768
30 cancel done 0/0/0 mem=c703f5b31206 snap=adc793fcfc3b
31 churn none mem=c703f5b31206 snap=adc793fcfc3b
32 reload applied=6 refusals=0 mem=c703f5b31206 snap=7a1b7c4295b8
33 acquire 0.10@root/a/a/f+1 mem=6480d6e48f8d snap=0a447f6ce742
34 shrink 0.6 done 0/0/0 mem=6480d6e48f8d snap=1d5424ab9a10
35 acquire 0.11@root/b+1 mem=6480d6e48f8d snap=6d561a8f8461
36 restart 1 (99) mem=6480d6e48f8d snap=961a40f7b153
37 complete 0.11 done 2/1/0 mem=0bb73036e5a9 snap=6e94a2ca6e78
38 acquire 1.0@root/b+4 mem=807c324f76dd snap=3ea0984343a5
39 acquire 1.1@root/a/i+1 mem=75b785443bc2 snap=738039ee266a
40 reload applied=7 refusals=0 mem=a5e07b4c132d snap=fb013dd5bb04
41 acquire 1.2@root/a/i+3 mem=8ce83f51fdb2 snap=9b1830b3e7e2
42 acquire 1.3@root/a/i+1 mem=3c646b251b15 snap=f947b7f6dc9b
43 cancel done 0/0/0 mem=3c646b251b15 snap=87df66a3f7a6
44 restart 2 (98) mem=3c646b251b15 snap=ec0383dc0741
45 acquire 2.0@root/b+3 mem=5b25cdb1f331 snap=f8c5ab17bd7d
46 extend 2.0 done 0/0/0 mem=588b96349bb2 snap=74cedfc9bc76
47 churn none mem=588b96349bb2 snap=74cedfc9bc76
48 acquire 2.1@root/b+2 mem=e3d1b3c89901 snap=fe897b6dc781
49 complete 1.2 done 3/0/0 mem=e3d1b3c89901 snap=14427ef22516
50 admit 2.2@root/a/a/b+2 mem=3939b839eb20 snap=f0b6f8191395
51 acquire 2.3@root/b+2 mem=6ce63bf4fead snap=d93ff4cc4b9a
52 cancel done 0/0/0 mem=6ce63bf4fead snap=3f7849f53d9b
53 churn none mem=6ce63bf4fead snap=3f7849f53d9b
54 churn none mem=6ce63bf4fead snap=3f7849f53d9b
55 reload applied=2 refusals=0 mem=6ce63bf4fead snap=f48028ba645a
56 extend 0.10 done 0/0/0 mem=8b52e65f4089 snap=611eec12712d
57 acquire 2.4@root/a/i+1 mem=165e09463b9a snap=57065b6690d7
58 shrink 2.0 done 0/0/0 mem=165e09463b9a snap=f39cc0133766
59 acquire 2.5@root/a/i+4 mem=559e306dc960 snap=871aa4b0510d
60 acquire 2.6@root/b+3 mem=528ff70a3bb5 snap=7ca1ed07a185
61 complete 1.3 done 6/5/0 mem=a3c9209afaa9 snap=7a571ca7e46c
62 extend 2.3 done 0/0/0 mem=04fa2273d8c4 snap=56ac53d68d5f
63 churn none mem=04fa2273d8c4 snap=56ac53d68d5f
64 extend 2.2 done 0/0/0 mem=75114ec9d0f8 snap=5557d67bd6f0
65 acquire 2.7@root/b+1 mem=3a28bb1e6472 snap=eff2cb4a0baa
66 acquire 2.8@root/b+4 mem=7204d654c9a4 snap=7d33669a947a
67 acquire 2.9@root/b+4 mem=af1dfcada3ef snap=9f4f25c52353
68 complete 2.9 done 5/1/0 mem=9789cfeeab6a snap=e0e91589e505
69 acquire 2.10@root/a/a/c+1 mem=9b042776709d snap=63b93959215c
70 restart 3 (97) mem=9b042776709d snap=ac4e32319eec
71 acquire 3.0@root/a/a/b+3 mem=5866f4876804 snap=a7a033361189
72 admit 3.1@root/a/a/f+3 mem=71b1253a205b snap=ac076dff6567
73 acquire 3.2@root/a/a/f+3 mem=59099ac206aa snap=16e740968796
74 complete 2.2 done 0/0/0 mem=59099ac206aa snap=6f29240085a8
75 cancel done 0/0/0 mem=59099ac206aa snap=abcf57c731cc
76 complete 3.2 done 2/0/0 mem=59099ac206aa snap=1ed5a9ae2798
77 acquire 3.3@root/a/a/b+2 mem=6a97be6f47ec snap=ee2e427a637d
78 acquire 3.4@root/a/a/c+1 mem=a275d5b8be95 snap=61f4d1146472
79 acquire 3.5@root/a/a/c+4 mem=ac418679a564 snap=bd45ccacd90c
80 churn none mem=ac418679a564 snap=bd45ccacd90c
81 acquire 3.6@root/a/a/b+4 mem=778f5d93335c snap=4ee987eb048f
82 cancel done 0/0/0 mem=778f5d93335c snap=1af9ad2c61ea
83 admit 3.7@root/a/b+3 mem=aaa3b70dc487 snap=543f50544417
84 acquire 3.8@root/a/a/b+4 mem=b613f5e12c2f snap=8cc948c1f2d0
85 acquire 3.9@root/a/a/i+1 mem=09b64b1e5122 snap=38bf24ddc3d9
86 shrink 3.1 done 0/0/0 mem=09b64b1e5122 snap=c32c53206502
87 cancel done 0/0/0 mem=09b64b1e5122 snap=48dbf4c77435
88 acquire 3.10@root/a/a/f+2 mem=725c8a80832c snap=909670160009
89 acquire 3.11@root/a/a/c+3 mem=a523230b7790 snap=f82fbf3ff228
90 reload applied=2 refusals=0 mem=a523230b7790 snap=46dc13d3d2de
91 line 70acda775f12 mem=a523230b7790 snap=46dc13d3d2de
92 acquire 3.12@root/a/a/c+4 mem=bb6bb6edf98d snap=e74c392a9865
93 reload applied=4 refusals=0 mem=bb6bb6edf98d snap=8d4998fafba3
94 acquire 3.13@root/b+1 mem=f5b93a8e970e snap=9ee939ba49e8
95 acquire 3.14@root/b+1 mem=8c1086c721cf snap=0571dd281373
96 acquire 3.15@root/b+2 mem=fe509f55e8c4 snap=29cf1f6eeb40
97 acquire 3.16@root/a/a/c+3 mem=46ce4a8ba820 snap=6d0e5de21bae
98 preview root/b,root/b,root/a/a/b,root/b mem=46ce4a8ba820 snap=6d0e5de21bae
99 complete 3.7 done 6/3/0 mem=e2f5aefeecbc snap=b5f8eeb6ab52
    """,
    """
0 acquire 0.0@root/d/b/b+4 mem=0e324a27eac6 snap=6d2dc6e99adc
1 shrink 0.0 done 0/0/0 mem=0e324a27eac6 snap=3abab9cb30fc
2 cancel done 0/0/0 mem=0e324a27eac6 snap=17e5b3787a36
3 reload applied=8 refusals=0 mem=df887961c1c8 snap=608337a9da54
4 admit 0.1@root/b+1 mem=a8d525f9ddd5 snap=a33a40b19d4f
5 complete 0.1 done 2/1/0 mem=28c6a147f693 snap=aab49274f14f
6 extend none mem=28c6a147f693 snap=aab49274f14f
7 acquire 0.2@root/c/c/a+2 mem=5f00346e4379 snap=92ff1474267c
8 complete 0.2 done 2/0/0 mem=5f00346e4379 snap=58ee7a97e5d7
9 extend none mem=5f00346e4379 snap=58ee7a97e5d7
10 acquire 0.3@root/d/a+3 mem=10e3dd81c9d6 snap=9d2afbf35d85
11 acquire 0.4@root/d/a+3 mem=7b1bbb86f0a1 snap=2c901cc2dff9
12 admit 0.5@root/b+1 mem=120fb7c5acab snap=f59c42d35825
13 shrink 0.4 done 0/0/0 mem=120fb7c5acab snap=e62fc4de6e11
14 shrink 0.3 done 0/0/0 mem=120fb7c5acab snap=08884816fa22
15 acquire 0.6@root/c/a+3 mem=c325b5d38111 snap=5c3178a2cab6
16 extend 0.3 done 0/0/0 mem=6c24cbf9ef94 snap=1855b4c930ab
17 acquire 0.7@root/b+2 mem=835b38a7138c snap=3bb2a2b35500
18 complete 0.4 done 2/1/0 mem=0d71c5d9efb3 snap=3a2eeca09b29
19 acquire 0.8@root/b+2 mem=34cb18fd7d27 snap=4c2c4b80700d
20 restart 1 (97) mem=34cb18fd7d27 snap=9e4c26b641a6
21 restart 2 (99) mem=34cb18fd7d27 snap=b63607ddcc1e
22 acquire 2.0@root/b+3 mem=67828f692eb4 snap=ef2416c3edbf
23 extend 0.8 done 0/0/0 mem=ce371317bb9e snap=d45379e36efa
24 acquire none-waiting mem=ce371317bb9e snap=d45379e36efa
25 attach x@c/c applied=2 mem=ce371317bb9e snap=cb997543c5cb
26 preview none-waiting mem=ce371317bb9e snap=cb997543c5cb
27 acquire 2.1@root/c/c/!x+1 mem=ffc64cfba72e snap=ce7af2e6307a
28 acquire 2.2@root/b+2 mem=6ea2f2b43df8 snap=d1dcbdb8b9a9
29 complete 0.5 done 3/2/0 mem=f247e582966e snap=187d93e8814b
30 acquire 2.3@root/c/a+4 mem=0297219594ce snap=6e2c4df7f01e
31 shrink 0.8 done 0/0/0 mem=0297219594ce snap=725c5b6b5cbc
32 acquire 2.4@root/a+4 mem=86ad5a93f356 snap=c257ba6fadd7
33 reload applied=2 refusals=0 mem=86ad5a93f356 snap=af231f08c24a
34 complete 2.4 done 2/0/0 mem=86ad5a93f356 snap=257d487c2b1b
35 reload applied=4 refusals=0 mem=86ad5a93f356 snap=67e5fbe7072d
36 acquire 2.5@root/c/c/a+1 mem=a2fdac231812 snap=37010c03abf9
37 preview root/c/c/a,root/a,root/c/b mem=a2fdac231812 snap=37010c03abf9
38 acquire 2.6@root/c/b+3 mem=7102983a9316 snap=9de6ad3ad2e5
39 attach z@c/c applied=2 mem=7102983a9316 snap=8d25a8d63c67
40 complete 0.3 done 1/0/0 mem=7102983a9316 snap=0dc85ae12444
41 attach y@c/c applied=2 mem=a6c284cf8831 snap=05bdf4664907
42 detach x@c/c applied=1 mem=a6c284cf8831 snap=5db8e17110d5
43 acquire 2.7@root/c/c/c+1 mem=0b56ad1a8bf7 snap=2b2ad2d1f937
44 admit 2.8@root/c/c/c+2 mem=ad2049f1c38e snap=cfa0183a6c65
45 extend 2.1 PathDraining(edge=AttachmentId(value=root/c/c/!x@3:1#1)) mem=ad2049f1c38e snap=cfa0183a6c65
46 acquire 2.9@root/d/a+1 mem=0c17a151774b snap=19efdaad83af
47 cancel done 0/0/0 mem=0c17a151774b snap=cf0dfe089b63
48 complete 2.9 done 3/2/0 mem=9dfc6777754f snap=4847aa4ebea8
49 acquire 2.10@root/a+3 mem=75345d6fbfa3 snap=4e32fb2c2ce9
50 admit 2.11@root/a+3 mem=80a6a09eda0e snap=f5a75195df4f
51 complete 0.7 done 3/1/0 mem=576ad12b9b7f snap=e4b69d992b13
52 preview root/c/c/!z,root/c/c/a,root/c/b,root/c/c/!z mem=576ad12b9b7f snap=e4b69d992b13
53 admit 2.12@root/a+3 mem=3fd276d2c7d5 snap=af70198048f6
54 complete 2.5 done 5/4/0 mem=09707ef5eb1d snap=77f2c798b6a4
55 acquire 2.13@root/c/b+3 mem=b2ec7068056a snap=0e77bf9e9d8f
56 admit 2.14@root/c/c/!z+2 mem=3bbcfff58968 snap=e6fe342e9b33
57 complete 0.8 done 1/0/0 mem=3bbcfff58968 snap=5d2bce905805
58 acquire 2.15@root/c/a+1 mem=df87010223a4 snap=b2b77f9d45cd
59 extend 2.7 done 0/0/0 mem=877694833ab1 snap=db7e2a724812
60 acquire 2.16@root/c/b+3 mem=57185a7756ad snap=53b72e450b8d
61 complete 2.0 done 6/3/0 mem=767a9f6c961d snap=c9556372110c
62 line 21b302b63b8e mem=767a9f6c961d snap=c9556372110c
63 complete 2.12 done 0/0/0 mem=767a9f6c961d snap=276b62836088
64 restart 3 (98) mem=767a9f6c961d snap=34322a1eeb36
65 acquire 3.0@root/c/c/!z+1 mem=93643bbbb75e snap=8a19bc9bb8c5
66 acquire 3.1@root/c/b+4 mem=180938a2b599 snap=f188f201d081
67 complete 2.6 done 1/0/0 mem=180938a2b599 snap=f5ca4232f82b
68 acquire 3.2@root/c/a+1 mem=d0c4fdf2e820 snap=f7b47b35b5c3
69 detach y@c/c applied=2 mem=98ce9b9560ae snap=efcb134261ff
70 admit 3.3@root/d/a+1 mem=f7b94a5757ac snap=4eea2257b4c1
71 acquire 3.4@root/c/a+3 mem=529a5ed8c92a snap=ca26f25d0465
72 complete 3.1 done 2/0/0 mem=529a5ed8c92a snap=41cd59032df5
73 restart 4 (99) mem=529a5ed8c92a snap=6d392fe26cfe
74 complete 2.13 done 1/0/0 mem=529a5ed8c92a snap=f0e5224f1041
75 acquire 4.0@root/c/b+3 mem=722652901629 snap=5564645f836f
76 admit 4.1@root/d/a+2 mem=11ef12ecef61 snap=a213fb6775a9
77 cancel done 0/0/0 mem=11ef12ecef61 snap=83cb5a9906ea
78 acquire 4.2@root/c/c/!z+2 mem=a59d60d64313 snap=a38f8fa0568b
79 acquire 4.3@root/c/c/!z+2 mem=e8f31f1c0602 snap=f2d21d13451f
80 acquire 4.4@root/c/b+1 mem=c44f2bfc9a6a snap=84015d0aee92
81 acquire 4.5@root/c/b+4 mem=4d7d52ea9cd8 snap=72206eb172b2
82 cancel done 0/0/0 mem=4d7d52ea9cd8 snap=8e1315316baf
83 acquire 4.6@root/a+4 mem=c09dd0633137 snap=778609331e81
84 restart 5 (96) mem=c09dd0633137 snap=b747bf8eb989
85 cancel done 0/0/0 mem=c09dd0633137 snap=5c7071211812
86 acquire 5.0@root/b+2 mem=fee67f9f5775 snap=d9674a793d3d
87 reload applied=6 refusals=0 mem=fee67f9f5775 snap=902187c2704b
88 complete 4.6 done 0/0/0 mem=fee67f9f5775 snap=3dd2ffd1af4f
89 acquire 5.1@root/c/c/c+3 mem=4db6c5cb1768 snap=6657b6d083a8
90 admit 5.2@root/c/c/a+1 mem=40db42be0cde snap=02e162102c73
91 cancel done 0/0/0 mem=40db42be0cde snap=0aaaf1e0dbae
92 admit 5.3@root/c/c/c+1 mem=1b27309e91cf snap=1868106d36a2
93 reload applied=4 refusals=0 mem=1b27309e91cf snap=92444032e363
94 complete 2.14 done 2/0/0 mem=1b27309e91cf snap=b973de4d610e
95 complete 4.5 done 6/2/0 mem=b6914427a58d snap=c2ea242537dd
96 restart 6 (97) mem=b6914427a58d snap=5c49f08c5748
97 complete 4.2 done 5/3/0 mem=2f94f48499cf snap=fd417d9641f3
98 complete 2.7 done 1/0/0 mem=2f94f48499cf snap=a2602b81d54a
99 acquire 6.0@root/b+3 mem=1f10472a4257 snap=0b43efb05372
    """,
    """
0 acquire 0.0@root/a+2 mem=46b26bb6507f snap=1cb77beabcea
1 acquire 0.1@root/b+2 mem=24b79c254d3f snap=404812d359da
2 admit 0.2@root/d/a+3 mem=34cc38095cd1 snap=f00923f8ea3c
3 shrink 0.1 done 0/0/0 mem=34cc38095cd1 snap=ac218003a217
4 acquire 0.3@root/b+2 mem=9046c31897d9 snap=398602741091
5 acquire 0.4@root/b+1 mem=fbce438c5bea snap=9d14f928cdb3
6 acquire 0.5@root/a+4 mem=ea47b4943152 snap=40c6461da3d9
7 acquire 0.6@root/b+2 mem=efe07d215700 snap=7d809b8ce9ba
8 complete 0.5 done 4/0/0 mem=efe07d215700 snap=163df1ab516d
9 shrink 0.6 done 0/0/0 mem=efe07d215700 snap=8f01f06a938b
10 shrink 0.0 done 0/0/0 mem=efe07d215700 snap=c81a64e88b4f
11 acquire 0.7@root/c/a+2 mem=a894dde1f36c snap=818ea44c4d3b
12 acquire 0.8@root/b+3 mem=ccae2b20694d snap=7659969aea8b
13 shrink 0.7 done 0/0/0 mem=ccae2b20694d snap=55f6fefa859a
14 extend 0.1 done 0/0/0 mem=5815b404ddf4 snap=389b98189caa
15 acquire 0.9@root/a+1 mem=8203ace621dd snap=7738c993a188
16 cancel done 0/0/0 mem=8203ace621dd snap=d646e872b1e3
17 acquire 0.10@root/d/a+3 mem=0bc6ae216a20 snap=8a66f8ddb6b8
18 shrink 0.2 done 0/0/0 mem=0bc6ae216a20 snap=a8c7598ddc40
19 acquire 0.11@root/b+4 mem=c85e4284f116 snap=1536fa8d98ad
20 cancel done 0/0/0 mem=c85e4284f116 snap=8cc02e550d5a
21 cancel done 0/0/0 mem=c85e4284f116 snap=70b856b755ce
22 churn none mem=c85e4284f116 snap=70b856b755ce
23 acquire 0.12@root/b+3 mem=cbd760dc1817 snap=c26b41ffd023
24 acquire 0.13@root/d/a+4 mem=3c34f7e7a3e8 snap=4b1f361668a9
25 acquire 0.14@root/d/a+3 mem=298910775cda snap=ae9f1c4f966b
26 acquire 0.15@root/d/a+1 mem=b71d41ca0d31 snap=4136199579aa
27 churn none mem=b71d41ca0d31 snap=4136199579aa
28 line ca8b9a494e06 mem=b71d41ca0d31 snap=4136199579aa
29 churn none mem=b71d41ca0d31 snap=4136199579aa
30 shrink 0.3 done 0/0/0 mem=b71d41ca0d31 snap=b5d89da80fd6
31 acquire 0.16@root/b+1 mem=00f1441c0bf5 snap=202dcf5cd4ef
32 complete 0.10 done 3/0/0 mem=00f1441c0bf5 snap=49c511f64512
33 reload applied=4 refusals=0 mem=e6a499cc12e0 snap=467aa0bb6b6c
34 acquire 0.17@root/d/a+1 mem=d58e54f83743 snap=27513e5f1312
35 cancel done 0/0/0 mem=d58e54f83743 snap=c7b414e7e479
36 acquire 0.18@root/b+3 mem=a794244aecfe snap=ab20066a7568
37 acquire 0.19@root/b+1 mem=537202909176 snap=2149d76eeca9
38 admit 0.20@root/a+2 mem=f9a0e9f23203 snap=0bd75082ad24
39 acquire 0.21@root/a+3 mem=9638d771ca66 snap=0bbe4ab28f41
40 acquire none-waiting mem=9638d771ca66 snap=0bbe4ab28f41
41 acquire none-waiting mem=9638d771ca66 snap=0bbe4ab28f41
42 reload applied=4 refusals=0 mem=9638d771ca66 snap=46bd59e43e93
43 complete 0.19 done 0/0/0 mem=9638d771ca66 snap=962101ec5ce6
44 acquire 0.22@root/a+2 mem=84254f4a5fc7 snap=e35693096ea7
45 preview root/d/f,root/d/f,root/d/f mem=84254f4a5fc7 snap=e35693096ea7
46 complete 0.11 done 5/1/0 mem=b25bbb7a58ae snap=cca6b405410c
47 complete 0.21 done 6/3/0 mem=1fbf02162f92 snap=ad4fb8906d6e
48 complete 0.18 done 4/1/0 mem=bce0ee7e49b7 snap=08a97b31c69d
49 complete 0.2 done 1/0/0 mem=bce0ee7e49b7 snap=24d76952733e
50 cancel done 0/0/0 mem=bce0ee7e49b7 snap=339e9d825ddf
51 restart 1 (96) mem=bce0ee7e49b7 snap=be3b21283126
52 acquire 1.0@root/b+2 mem=36e2c8b0b649 snap=2f613c30b796
53 admit 1.1@root/d/f+3 mem=47da6f9c9087 snap=a5de0a05e744
54 acquire 1.2@root/b+4 mem=8ebe666d65c6 snap=5000e03a6124
55 admit 1.3@root/b+3 mem=dc234f6530c4 snap=9e80272b8195
56 acquire 1.4@root/d/g+2 mem=c520cdd0e5aa snap=5d009658f0d6
57 complete 0.12 done 4/1/0 mem=516d9341acdd snap=7f7cb45cc51a
58 acquire 1.5@root/d/a+2 mem=82d8baadb9ca snap=5b207ab7baa9
59 acquire 1.6@root/b+3 mem=d5d5f4184db8 snap=5a188583d3f2
60 acquire 1.7@root/d/f+4 mem=db45ad75081a snap=b2477f04ee69
61 churn none mem=db45ad75081a snap=b2477f04ee69
62 acquire 1.8@root/b+2 mem=d27047246f03 snap=7bca2636df8b
63 acquire 1.9@root/b+1 mem=55b696666550 snap=fe88f87f19dc
64 restart 2 (96) mem=55b696666550 snap=4cfa492fdf10
65 acquire 2.0@root/d/a+4 mem=f8478ce6c4d0 snap=d0805c6977e3
66 shrink 0.20 done 0/0/0 mem=f8478ce6c4d0 snap=3f81e4693ecb
67 acquire 2.1@root/a+2 mem=bf5e6d8f14ac snap=5bc181fc74c2
68 acquire 2.2@root/a+3 mem=f37d69573041 snap=1c79f73ad842
69 admit 2.3@root/d/a+2 mem=17b669800c34 snap=000b008dd2a7
70 complete 2.1 done 0/0/0 mem=17b669800c34 snap=33445bf4d6ec
71 acquire 2.4@root/a+1 mem=9d8ea0ee15da snap=747d06e8fe53
72 acquire 2.5@root/b+2 mem=f80f2172fdca snap=ea77dc743825
73 complete 1.1 done 2/0/0 mem=f80f2172fdca snap=ce49046ce101
74 line 3a80ff374a17 mem=f80f2172fdca snap=ce49046ce101
75 complete 1.2 done 1/0/0 mem=f80f2172fdca snap=751588541074
76 acquire 2.6@root/d/f+3 mem=f0e93a432890 snap=365e8cbca37f
77 acquire 2.7@root/b+1 mem=57237bf5c2c5 snap=cf3cc53237ae
78 shrink 1.3 done 0/0/0 mem=57237bf5c2c5 snap=d42e94f041f3
79 restart 3 (99) mem=57237bf5c2c5 snap=0adb4a3dfbc8
80 restart 4 (99) mem=57237bf5c2c5 snap=223954075d35
81 complete 0.15 done 2/1/0 mem=597b2284ef9c snap=b7a02fecdaf4
82 complete 0.20 done 6/5/0 mem=7b119bfb97f9 snap=73e9233424f0
83 acquire 4.0@root/d/f+3 mem=da33dad2b129 snap=6bbd3839f833
84 cancel done 0/0/0 mem=da33dad2b129 snap=7c1ab82f9745
85 complete 2.2 done 5/2/0 mem=390ba0b7115b snap=4e3a070defa9
86 churn none mem=390ba0b7115b snap=4e3a070defa9
87 acquire 4.1@root/d/f+4 mem=0cad38566c32 snap=84590c050293
88 churn none mem=0cad38566c32 snap=84590c050293
89 reload applied=5 refusals=0 mem=0cad38566c32 snap=96a11ed7e254
90 churn none mem=0cad38566c32 snap=96a11ed7e254
91 admit 4.2@root/d/a+3 mem=6a1ec6716369 snap=9cef1184f65d
92 acquire 4.3@root/b+4 mem=742e88792df8 snap=e7d6c5ac021a
93 churn none mem=742e88792df8 snap=e7d6c5ac021a
94 extend 1.5 done 0/0/0 mem=9983e651139f snap=d79e104e0da6
95 acquire none-waiting mem=9983e651139f snap=d79e104e0da6
96 complete 4.0 done 6/3/0 mem=da3e4f0ac71f snap=1c58c53aa66c
97 acquire 4.4@root/d/f+1 mem=b2b81b7bdd21 snap=602fd5ff5768
98 complete 1.7 done 1/0/0 mem=b2b81b7bdd21 snap=10fe49256041
99 cancel done 0/0/0 mem=b2b81b7bdd21 snap=57d6f3222383
    """,
    """
0 extend none mem=8c132552e765 snap=b112d1d05c1d
1 acquire 0.0@root/b/a/a+1 mem=fba3d54b4a77 snap=a9efccf183c2
2 acquire 0.1@root/a/a+2 mem=7fdce8dfc206 snap=16750dacc2d9
3 complete 0.1 done 1/0/0 mem=7fdce8dfc206 snap=54673ead90e7
4 complete 0.0 done 1/0/0 mem=7fdce8dfc206 snap=32e23b836baa
5 acquire 0.2@root/a/a+4 mem=f3ae24b52cdb snap=178952a7a7cb
6 churn none mem=f3ae24b52cdb snap=178952a7a7cb
7 complete 0.2 done 5/1/0 mem=6978d3e31d87 snap=20deb3247343
8 acquire 0.3@root/a/b/a+1 mem=b39d86ebeb7f snap=bd645cdd5afa
9 acquire 0.4@root/a/a+3 mem=0f159be48c95 snap=09db2a23abe1
10 acquire none-waiting mem=0f159be48c95 snap=09db2a23abe1
11 churn none mem=0f159be48c95 snap=09db2a23abe1
12 acquire none-waiting mem=0f159be48c95 snap=09db2a23abe1
13 acquire 0.5@root/a/a+2 mem=ebe1fdbf8a9b snap=470b10430cf8
14 restart 1 (99) mem=ebe1fdbf8a9b snap=d1864ba5cd5a
15 extend 0.5 done 0/0/0 mem=6917cabbcbfb snap=35ad5c0e3564
16 line e8350d7594cc mem=6917cabbcbfb snap=35ad5c0e3564
17 churn none mem=6917cabbcbfb snap=35ad5c0e3564
18 acquire 1.0@root/b/a/a+4 mem=e72f9378972b snap=ae8931ae7f2a
19 acquire 1.1@root/b/a/a+4 mem=5cc143b965f1 snap=6d7b482e4cf8
20 extend 0.5 done 0/0/0 mem=818ef63c44b5 snap=8b21a63dc0aa
21 complete 0.4 done 4/1/0 mem=3f6621b1aa2d snap=288a9c5615b7
22 complete 0.3 done 4/3/0 mem=9a5f1a45f762 snap=ae2871f272af
23 admit 1.2@root/a/a+3 mem=339674379a03 snap=fbca53732091
24 acquire 1.3@root/a/b/b+1 mem=abb3da9fc9c7 snap=e01bccd2c841
25 extend 0.5 done 0/0/0 mem=1a169e3c2190 snap=6f2254d0e8d3
26 cancel done 0/0/0 mem=1a169e3c2190 snap=1249636a819a
27 acquire 1.4@root/a/b/a+3 mem=6ecd84dae5e3 snap=ea4c16b5a2cb
28 reload applied=9 refusals=0 mem=41771fbed620 snap=68c3cefcc177
29 admit 1.5@root/a/b/a+1 mem=5a43ac04eb1d snap=cb40411f7ebe
30 acquire 1.6@root/a/a+1 mem=22ec6a872852 snap=2a30e67a63a5
31 complete 1.0 done 3/0/0 mem=22ec6a872852 snap=ecba075f8f0b
32 admit 1.7@root/a/a+3 mem=b8819185edc3 snap=baed64b193e4
33 complete 1.5 done 1/0/0 mem=b8819185edc3 snap=48ce523cce11
34 acquire 1.8@root/a/a+2 mem=f449bcbb9f1d snap=b94d6f697fd7
35 complete 1.2 done 0/0/0 mem=f449bcbb9f1d snap=fb72e1e14985
36 acquire 1.9@root/a/b/a+1 mem=063365a5586e snap=6f0cd170fae7
37 acquire 1.10@root/a/b/b+2 mem=9d0974a4cadb snap=1b6dc89fe430
38 acquire 1.11@root/a/b/a+2 mem=e853b8cfb0be snap=f97ddeae8e3d
39 complete 1.11 done 5/3/0 mem=988936980ce4 snap=50cbc0c7e8ca
40 acquire 1.12@root/b/a/a+2 mem=19bb9fcdc353 snap=401f662d298a
41 acquire none-waiting mem=19bb9fcdc353 snap=401f662d298a
42 complete 1.10 done 4/2/0 mem=247864ef823f snap=92cb24137ea3
43 restart 2 (99) mem=247864ef823f snap=6c4ab1c1f10d
44 acquire none-waiting mem=247864ef823f snap=6c4ab1c1f10d
45 acquire 2.0@root/b/a/a+2 mem=f482a27e5f3b snap=983ac39af43b
46 reload applied=2 refusals=0 mem=f482a27e5f3b snap=43b4a7897ee7
47 restart 3 (99) mem=f482a27e5f3b snap=4eec5dcf7c4b
48 line a7ff18cfa97e mem=f482a27e5f3b snap=4eec5dcf7c4b
49 acquire 3.0@root/a/b/b+1 mem=ba750e87c9c7 snap=b08b7f1ab74a
50 line ed179292e2d5 mem=ba750e87c9c7 snap=b08b7f1ab74a
51 acquire 3.1@root/a/d+1 mem=772e0e786b0b snap=197c10ce98b7
52 acquire 3.2@root/b/a/a+1 mem=ebd689f228ca snap=341f4c2f9822
53 acquire 3.3@root/b/a/a+3 mem=b253a48e2d75 snap=34885184ea46
54 complete 2.0 done 1/0/0 mem=b253a48e2d75 snap=1774276f7058
55 admit 3.4@root/a/d+3 mem=00a9cc40e404 snap=6e5f13e1bd93
56 acquire 3.5@root/b/a/a+3 mem=60ba83928505 snap=35b4f52164e7
57 extend 1.1 done 0/0/0 mem=994a3d1c382e snap=72cb6533df54
58 reload applied=4 refusals=0 mem=994a3d1c382e snap=6578393503f7
59 extend 1.12 done 0/0/0 mem=7ee01c35307a snap=9ca881a69e52
60 acquire 3.6@root/a/b/a+4 mem=d80453e8c31c snap=d53302b3511f
61 acquire 3.7@root/a/b/a+4 mem=891a814616f0 snap=7bd32f36907c
62 restart 4 (97) mem=891a814616f0 snap=19de31db65d1
63 complete 3.6 done 5/1/0 mem=a353da3b76a2 snap=6442a6d4a5e7
64 reload applied=2 refusals=0 mem=a353da3b76a2 snap=b6967f8ac93a
65 churn none mem=a353da3b76a2 snap=b6967f8ac93a
66 churn none mem=a353da3b76a2 snap=b6967f8ac93a
67 admit 4.0@root/a/b/a+3 mem=c3dd394399f6 snap=16f9a7b31d36
68 acquire 4.1@root/b/a/a+4 mem=3558db008b35 snap=24cfad8b2900
69 complete 3.4 done 1/0/0 mem=3558db008b35 snap=5b1f080544b3
70 cancel done 0/0/0 mem=3558db008b35 snap=31cc61ba423e
71 complete 4.0 done 1/0/0 mem=3558db008b35 snap=8303753662bf
72 acquire 4.2@root/a/b/b+4 mem=b69bc53f4fa1 snap=29a89c782186
73 acquire 4.3@root/a/a+1 mem=a14799850624 snap=597a0d5f55db
74 acquire 4.4@root/b/a/a+3 mem=4aa79335222d snap=8626f8d072da
75 complete 1.7 done 6/3/0 mem=283910883bc7 snap=13d60c47f20a
76 preview root/b/a/a,root/b/a/a,root/b/a/a mem=283910883bc7 snap=13d60c47f20a
77 acquire 4.5@root/b/a/a+4 mem=b671a3a512ae snap=e810696368e4
78 restart 5 (98) mem=b671a3a512ae snap=2d27dd644091
79 acquire 5.0@root/b/a/a+2 mem=637efe639c4e snap=08c3dd5605de
80 acquire 5.1@root/a/d+1 mem=d85c3557adb0 snap=774c709a1840
81 complete 4.4 done 6/3/0 mem=477f828d4469 snap=b4bf686c759f
82 acquire 5.2@root/a/a+2 mem=92b3c995e10e snap=a31cc15445bf
83 line a538493a0faa mem=92b3c995e10e snap=a31cc15445bf
84 acquire 5.3@root/a/b/b+2 mem=5e868fbc220b snap=dc6b95f9e0f3
85 acquire 5.4@root/a/d+1 mem=c07d8c971836 snap=b8a3697d9159
86 cancel done 0/0/0 mem=c07d8c971836 snap=da901bde3d0c
87 acquire 5.5@root/a/b/b+4 mem=3caeb0e289b6 snap=56215a6d5f9f
88 acquire 5.6@root/b/a/a+4 mem=3431219f4300 snap=83480fee0a67
89 complete 5.3 done 3/1/0 mem=2b6eda611df5 snap=c474336efbea
90 line 75a45e3c4305 mem=2b6eda611df5 snap=c474336efbea
91 acquire 5.7@root/a/b/a+3 mem=a2d492586c36 snap=275b98cbd832
92 shrink 4.1 done 0/0/0 mem=a2d492586c36 snap=e17a30d97100
93 churn none mem=a2d492586c36 snap=e17a30d97100
94 acquire 5.8@root/b/a/a+2 mem=064b58318004 snap=e42403c4bece
95 extend 1.4 done 0/0/0 mem=4589fcaf6613 snap=c0beb1e3e18c
96 acquire 5.9@root/a/d+4 mem=228832a2cc2b snap=a2140a408bbc
97 shrink 5.0 done 0/0/0 mem=228832a2cc2b snap=dd77421c0de7
98 restart 6 (98) mem=228832a2cc2b snap=2561e4e54ba8
99 complete 3.5 done 1/0/0 mem=228832a2cc2b snap=1d6a61bf90fa
    """,
    """
0 reload applied=8 refusals=0 mem=8c132552e765 snap=3a608ef27fd7
1 extend none mem=8c132552e765 snap=3a608ef27fd7
2 acquire 0.0@root/h/d/c+4 mem=fb7669796a6d snap=098954681fc8
3 cancel done 0/0/0 mem=fb7669796a6d snap=1c07969cde99
4 acquire 0.1@root/h/d/c+1 mem=fb7669796a6d snap=dcc2c2038931
5 acquire 0.2@root/f+4 mem=6a3f561349f4 snap=774ac70cb807
6 shrink 0.2 done 0/0/0 mem=6a3f561349f4 snap=7076dd3a0cb2
7 preview root/h/e/b,root/g/a/b mem=6a3f561349f4 snap=7076dd3a0cb2
8 extend 0.1 done 0/0/0 mem=6e5dbd7f1309 snap=5494e0047bcf
9 acquire 0.3@root/g/a/b+2 mem=f8d53cde8cef snap=8fbef0680603
10 acquire 0.4@root/b/c/d+1 mem=e7957a2d0a72 snap=eae69e55fc3e
11 acquire 0.5@root/e+4 mem=840e8e54a0dd snap=dfa8ee6f00b2
12 reload applied=2 refusals=0 mem=840e8e54a0dd snap=2899e12f71e6
13 acquire 0.6@root/c/a+2 mem=75b833f322d9 snap=975c3b261777
14 restart 1 (98) mem=75b833f322d9 snap=8f9a92590f9a
15 complete 0.1 done 1/0/0 mem=75b833f322d9 snap=9084c8c4aa75
16 complete 0.2 done 4/1/0 mem=b22b1b98ee7d snap=dc836141cabb
17 acquire 1.0@root/h/f+2 mem=a6df50fac7e1 snap=041d185a3265
18 acquire 1.1@root/g/b/a+1 mem=760a39b725d8 snap=1cd4ab61ddd5
19 complete 1.1 done 0/0/0 mem=760a39b725d8 snap=7710c03620a1
20 cancel done 0/0/0 mem=760a39b725d8 snap=11fa9d31f9ce
21 reload applied=6 refusals=0 mem=7a25f6511938 snap=873c8532bf8e
22 acquire 1.2@root/h/e/a+2 mem=84fe370d844a snap=a8f165fdf1bb
23 complete 1.0 done 3/1/0 mem=7c0651909c3e snap=64e40be85dee
24 acquire 1.3@root/g/a/a+3 mem=754417cce801 snap=64c0a9a98b58
25 complete 0.3 done 2/0/0 mem=754417cce801 snap=2c9dd43a8ba5
26 complete 1.2 done 5/3/0 mem=eec773e7defe snap=df56a83d0b13
27 line 3d9788e5ba8c mem=eec773e7defe snap=df56a83d0b13
28 acquire 1.4@root/f+2 mem=36270a33157b snap=d650f0427b42
29 complete 0.6 done 4/2/0 mem=588c49d61af8 snap=aeac74b84398
30 acquire 1.5@root/b/c/f+1 mem=1dce24ab1b56 snap=d6d46cd46625
31 acquire 1.6@root/e+2 mem=5704a9a7c85f snap=078ee1b3022d
32 admit 1.7@root/h/e/a+3 mem=9338650a83e0 snap=8877a6323765
33 acquire 1.8@root/g/a/b+2 mem=448fb649f9a9 snap=a3e3c8ffee1f
34 acquire 1.9@root/h/d/c+2 mem=e0ed120fc3fc snap=672a46279621
35 attach z@h applied=2 mem=e0ed120fc3fc snap=4737b296f263
36 complete 1.4 done 1/0/0 mem=e0ed120fc3fc snap=bc53b462e2ec
37 acquire 1.10@root/b/c/d+4 mem=a3ef498df4e8 snap=b39949bf7949
38 acquire 1.11@root/f+1 mem=122c2e77265c snap=626ea612c9cd
39 preview root/f,root/f mem=122c2e77265c snap=626ea612c9cd
40 acquire 1.12@root/f+1 mem=bc14af09b41e snap=b83b7e6c6f6f
41 detach z@h applied=2 mem=bc14af09b41e snap=882f01b68307
42 acquire 1.13@root/f+4 mem=50ccce158152 snap=f77530abf6e7
43 extend 1.10 done 0/0/0 mem=5db545ae20db snap=56fc8919ca6b
44 acquire 1.14@root/h/d/a+3 mem=b1694df1b820 snap=923af87743fb
45 cancel done 0/0/0 mem=b1694df1b820 snap=57d992668cd8
46 complete 1.14 done 4/1/0 mem=15a6e0f64e29 snap=f498fe0445b4
47 acquire 1.15@root/g/a/a+3 mem=203f0f41ecc1 snap=edd18c44a8c8
48 reload applied=4 refusals=0 mem=203f0f41ecc1 snap=4e70a533d351
49 complete 0.4 done 1/0/0 mem=203f0f41ecc1 snap=85e7dad33bca
50 complete 1.11 done 5/4/0 mem=382344413f83 snap=97db9c74f018
51 acquire 1.16@root/h/d/c+3 mem=f8cf7e7a5e65 snap=ec1878ac90ce
52 preview root/g/a/b,root/c/a,root/g/a/b,root/h/d/c mem=f8cf7e7a5e65 snap=ec1878ac90ce
53 complete 1.13 done 3/0/0 mem=f8cf7e7a5e65 snap=88b88a23f225
54 acquire 1.17@root/g/a/a+1 mem=de3c66edd199 snap=0164b3eff71a
55 acquire 1.18@root/g/a/b+3 mem=d5f07ac52380 snap=4a5192641517
56 complete 1.16 done 1/0/0 mem=d5f07ac52380 snap=dcd9e4abf88a
57 shrink 1.10 done 0/0/0 mem=d5f07ac52380 snap=19d904633485
58 acquire 1.19@root/h/d/c+3 mem=3acb7f35c1f3 snap=b97a8e35ec57
59 restart 2 (96) mem=3acb7f35c1f3 snap=0aabbd1bf01b
60 line 7a5da3827e09 mem=3acb7f35c1f3 snap=0aabbd1bf01b
61 attach y@h/d applied=2 mem=3acb7f35c1f3 snap=5d4bc14aad23
62 cancel done 0/0/0 mem=3acb7f35c1f3 snap=51f496c35c47
63 acquire 2.0@root/b/c/g+2 mem=40f26b90f59b snap=4b17a91db604
64 reload applied=6 refusals=0 mem=40f26b90f59b snap=d391284233f4
65 acquire 2.1@root/a+4 mem=82d65f8f9ef5 snap=48d0473f309b
66 cancel done 0/0/0 mem=82d65f8f9ef5 snap=6fa386ff24e1
67 acquire 2.2@root/g/a/b+2 mem=3f1e53b9b2ad snap=73d83b15cfb7
68 preview root/g/a/b,root/h/d/c,root/c/a mem=3f1e53b9b2ad snap=73d83b15cfb7
69 restart 3 (97) mem=3f1e53b9b2ad snap=aa520e4dc011
70 cancel done 0/0/0 mem=3f1e53b9b2ad snap=d295932fb121
71 cancel done 0/0/0 mem=3f1e53b9b2ad snap=dac5c6559fcd
72 detach y@h/d applied=2 mem=3f1e53b9b2ad snap=c08c8e9681cb
73 acquire 3.0@root/g/a/b+2 mem=a41c1b448ec8 snap=112bcc57682d
74 complete 2.2 done 1/0/0 mem=a41c1b448ec8 snap=c51aa1f5cc5a
75 acquire 3.1@root/a+3 mem=123dd50e2b68 snap=39d276bdc6f3
76 reload applied=0 refusals=0 mem=123dd50e2b68 snap=39d276bdc6f3
77 complete 2.0 done 6/4/0 mem=8405dce8ef88 snap=c042cdb7c903
78 acquire 3.2@root/c/b+2 mem=9dd00c97c318 snap=92574ce3db9c
79 complete 3.0 done 2/0/0 mem=9dd00c97c318 snap=bf8b7b1d93ab
80 acquire 3.3@root/g/a/b+3 mem=e5a9066e8fa6 snap=85675987c202
81 complete 1.5 done 4/3/0 mem=3adf0bb815ac snap=19fbdaf7b25a
82 acquire 3.4@root/h/d/e+1 mem=c6334483572c snap=68a814d6424c
83 cancel done 0/0/0 mem=c6334483572c snap=8c1e900e4901
84 acquire 3.5@root/g/a/b+2 mem=c04716307e3e snap=d6588af306fa
85 acquire 3.6@root/h/d/c+4 mem=4c55b6d8c241 snap=26ba7ad0e355
86 acquire 3.7@root/g/b/a+2 mem=3ef55bb48a6d snap=20ece21321ed
87 reload applied=2 refusals=0 mem=3ef55bb48a6d snap=b6873b665f55
88 complete 3.1 done 2/0/0 mem=3ef55bb48a6d snap=b4c8929b628b
89 attach x@h/d applied=2 mem=3ef55bb48a6d snap=116287a4b131
90 complete 1.9 done 0/0/0 mem=3ef55bb48a6d snap=90341978c292
91 acquire 3.8@root/a+1 mem=33a6c99c9215 snap=99beb2cfe228
92 acquire 3.9@root/h/d/c+3 mem=bbe55345b57c snap=03f7a93f6e25
93 preview root/a mem=bbe55345b57c snap=03f7a93f6e25
94 acquire 3.10@root/a+2 mem=3662053ec039 snap=9621fe9bccc8
95 acquire 3.11@root/a+1 mem=4ce7bbd945e8 snap=27f2ee8f0ed5
96 reload applied=4 refusals=0 mem=05b908a18c4d snap=f5cfe82ad4c6
97 acquire 3.12@root/a+3 mem=68783f2671b8 snap=4cb74c6d78d4
98 admit 3.13@root/h/d/a+1 mem=073f49f08a8b snap=508ece72b295
99 admit 3.14@root/b/a/a+2 mem=06f13af08b0e snap=f0e547cfbead
    """,
    """
0 acquire 0.0@root/a/c+3 mem=1ef05667a5de snap=04769de27118
1 acquire 0.1@root/c/c+2 mem=afe481cdcf17 snap=25fb20030301
2 complete 0.1 done 5/3/0 mem=810939ceac62 snap=9d5c24668a3c
3 acquire 0.2@root/a/a+2 mem=843c7b270dab snap=95d06eabff6f
4 line 7ec99e34db67 mem=843c7b270dab snap=95d06eabff6f
5 acquire 0.3@root/a/b+3 mem=3fe86f82e54e snap=842d5b23615f
6 restart 1 (99) mem=3fe86f82e54e snap=d218a3221a0c
7 restart 2 (96) mem=3fe86f82e54e snap=37ba1fa25d6b
8 acquire 2.0@root/b+3 mem=d0e7a0e4ae7e snap=593d74499541
9 admit 2.1@root/c/c+2 mem=a4cdc34eb340 snap=07854f573bdd
10 admit 2.2@root/a/e/a+3 mem=2ae0e5f4c8a8 snap=3d808d54f51a
11 complete 2.0 done 2/0/0 mem=2ae0e5f4c8a8 snap=1db687ccb26f
12 complete 0.2 done 2/0/0 mem=2ae0e5f4c8a8 snap=f6a9b3f73925
13 admit 2.3@root/a/e/c+1 mem=496e3295f0f0 snap=8e18b1901314
14 acquire 2.4@root/a/d+3 mem=06815a510d36 snap=60b435ec6037
15 complete 2.4 done 2/0/0 mem=06815a510d36 snap=cee697e9077a
16 complete 0.3 done 0/0/0 mem=06815a510d36 snap=a9708c8ae3f8
17 admit 2.5@root/b+1 mem=cc08e6b6792f snap=03706d17ee13
18 complete 2.3 done 1/0/0 mem=cc08e6b6792f snap=6183c58e5809
19 acquire 2.6@root/c/b+4 mem=5471ad7d0066 snap=8158842159e0
20 acquire 2.7@root/b+3 mem=fd4c8d2d5dde snap=4e2ae62cab63
21 acquire 2.8@root/a/c+2 mem=267a94db080d snap=cfefb3718382
22 preview root/a/b,root/a/g/b mem=267a94db080d snap=cfefb3718382
23 acquire 2.9@root/a/b+1 mem=ccc2a79697de snap=505aef9cc99b
24 shrink 2.1 done 0/0/0 mem=ccc2a79697de snap=214adfd9c7e0
25 complete 2.7 done 3/0/0 mem=ccc2a79697de snap=7989cfd67f0c
26 complete 0.0 done 5/2/0 mem=350c5e1a7514 snap=56aa92e7748f
27 acquire 2.10@root/c/a+4 mem=40ff6542c766 snap=6f61a4fea708
28 complete 2.6 done 5/1/0 mem=77476d2ce72b snap=f68b98a94589
29 acquire 2.11@root/a/b+3 mem=763d1c6e01ab snap=6bf92790b80c
30 acquire 2.12@root/c/a+3 mem=6ba2323f1adc snap=479df154a690
31 acquire 2.13@root/a/a+1 mem=33acb3018faa snap=9095fbd06638
32 acquire 2.14@root/a/d+3 mem=32299eddc0a8 snap=b811ce71a000
33 complete 2.14 done 2/0/0 mem=32299eddc0a8 snap=7744876c90c5
34 extend 2.13 done 0/0/0 mem=bddd4440120f snap=8f668ad9016f
35 shrink 2.13 done 0/0/0 mem=bddd4440120f snap=5e229210e411
36 acquire 2.15@root/a/b+2 mem=9a13c14555d5 snap=bb73998879eb
37 line fac59f43c094 mem=9a13c14555d5 snap=bb73998879eb
38 complete 2.9 done 5/4/0 mem=7fd54b3737dd snap=c3971ecc64e1
39 acquire 2.16@root/c/a+2 mem=40cb2d316f61 snap=8b97d0f91c6c
40 restart 3 (97) mem=40cb2d316f61 snap=973c1e3f26de
41 complete 2.10 done 1/0/0 mem=40cb2d316f61 snap=ce8bfd42bae5
42 restart 4 (99) mem=40cb2d316f61 snap=f3daaeae345c
43 acquire 4.0@root/c/b+1 mem=1bddc16881f5 snap=cafea20a744b
44 complete 2.11 done 6/3/0 mem=2f30c340521b snap=011031a80631
45 complete 2.13 done 2/1/0 mem=f92fa78ce5af snap=202f3929bc3d
46 acquire 4.1@root/a/g/a+4 mem=6623a05013af snap=c3a5dceb7522
47 acquire 4.2@root/a/f+1 mem=1190d7269d28 snap=8e0c3c8ad9e8
48 acquire 4.3@root/c/a+2 mem=446be2179084 snap=bb09ec3c3fa3
49 acquire 4.4@root/c/a+4 mem=bc6b644b4e55 snap=06a1edae798c
50 acquire 4.5@root/a/g/a+3 mem=720ba7ea174b snap=d81171e7edae
51 admit 4.6@root/a/e/a+3 mem=2c4a5253e3e1 snap=2fbe21c2d203
52 complete 2.1 done 1/0/0 mem=2c4a5253e3e1 snap=bf2cf3ff22ad
53 complete 2.8 done 1/0/0 mem=2c4a5253e3e1 snap=e982f770e25d
54 acquire 4.7@root/c/b+1 mem=8c56cf88a629 snap=61f423031cd9
55 line 3b8b677b9104 mem=8c56cf88a629 snap=61f423031cd9
56 reload applied=2 refusals=0 mem=8c56cf88a629 snap=06f6a91cc789
57 acquire 4.8@root/a/g/b+1 mem=07099b43a4d2 snap=99939975c511
58 extend 4.5 done 0/0/0 mem=fe8ddfda0662 snap=ef1e77b0a3c6
59 restart 5 (98) mem=fe8ddfda0662 snap=5e931ebbc8bd
60 line 168fa7a33e0c mem=fe8ddfda0662 snap=5e931ebbc8bd
61 extend 4.8 done 0/0/0 mem=1eb417ed5b14 snap=684e6cd79d7b
62 complete 4.1 done 1/0/0 mem=1eb417ed5b14 snap=9f2b5f3f7e48
63 complete 4.8 done 4/2/0 mem=fbc2f390c655 snap=5014b7570e70
64 acquire 5.0@root/c/a+2 mem=7d812ac21878 snap=c5da5a54b26d
65 admit 5.1@root/c/h+1 mem=23a538023c71 snap=560bb4457d14
66 cancel done 0/0/0 mem=23a538023c71 snap=0621224f8776
67 attach x@a/e applied=2 mem=23a538023c71 snap=cbec0f890b19
68 acquire 5.2@root/c/a+2 mem=16b35b3a6fa4 snap=1e384733fe72
69 attach x@a/e applied=0 mem=16b35b3a6fa4 snap=1e384733fe72
70 admit 5.3@root/c/h+1 mem=7cfa8c3c2df6 snap=dda95ae99eea
71 extend 5.3 done 0/0/0 mem=40cc3a7ff194 snap=bdbd3d2e0735
72 acquire 5.4@root/a/a+3 mem=917ec6596cc1 snap=c1e57e3624c6
73 cancel done 0/0/0 mem=917ec6596cc1 snap=39bc7dde3ddc
74 attach y@a/e applied=2 mem=917ec6596cc1 snap=039dee84c978
75 reload applied=5 refusals=0 mem=917ec6596cc1 snap=03e4c0e48bcf
76 acquire 5.5@root/b+1 mem=24286895b3d2 snap=62a9779bb330
77 acquire 5.6@root/c/b+1 mem=c62354154048 snap=999155e351d9
78 cancel done 0/0/0 mem=c62354154048 snap=fd2b7f194c6b
79 shrink 2.16 done 0/0/0 mem=c62354154048 snap=36c48442ebba
80 acquire 5.7@root/a/c+1 mem=554a174a7d2e snap=c842f29066e5
81 restart 6 (98) mem=554a174a7d2e snap=a2d91ecb9149
82 acquire 6.0@root/a/g/a+1 mem=c9caa203a487 snap=983bde84ca45
83 acquire 6.1@root/c/c+4 mem=f578a7ec9cf0 snap=39f4a042993a
84 acquire 6.2@root/a/c+3 mem=7dbb26b9fcd9 snap=c2c4f8b663fd
85 acquire 6.3@root/a/d+3 mem=548a9b0c7fdf snap=a2f6e1bf8200
86 complete 4.6 done 3/0/0 mem=548a9b0c7fdf snap=d2900384823c
87 reload applied=10 refusals=5 mem=548a9b0c7fdf snap=864c28d4d2f3
88 reload applied=2 refusals=5 mem=548a9b0c7fdf snap=dd55be1e7f1f
89 cancel done 0/0/0 mem=548a9b0c7fdf snap=425eea0efdb0
90 restart 7 (98) mem=548a9b0c7fdf snap=47b62fa3a415
91 reload applied=5 refusals=4 mem=4aed59a23703 snap=b31cd11e7b4f
92 cancel done 0/0/0 mem=4aed59a23703 snap=5f0ff81aba03
93 complete 5.5 done 3/2/0 mem=6f7f65a3ab31 snap=37bf7ad349a7
94 complete 6.3 done 5/2/0 mem=e6ffbb70652d snap=90bc62c78cc5
95 line 272fbfdd3927 mem=e6ffbb70652d snap=90bc62c78cc5
96 attach y@a/e applied=0 mem=e6ffbb70652d snap=90bc62c78cc5
97 acquire 7.0@root/a/a+1 mem=d1bdfdb320cb snap=9eeba9a81584
98 acquire 7.1@root/a/e/d+3 mem=792c797b078a snap=d2c5b9be3429
99 complete 5.4 done 1/0/0 mem=792c797b078a snap=7c3ab5cdbad9
    """,
    """
0 reload applied=8 refusals=0 mem=8c132552e765 snap=153cb65da7d9
1 acquire 0.0@root/b/a/d+4 mem=868578ea6f80 snap=6f914e23b081
2 extend 0.0 done 0/0/0 mem=d6e9fba3c76a snap=4b4e1e1ee90c
3 acquire 0.1@root/a/c+4 mem=6a1e1db380f6 snap=961b6502dbc5
4 acquire 0.2@root/b/a/b+3 mem=194129ecef10 snap=a362201a1c33
5 acquire 0.3@root/a/c+3 mem=b23cc5fc3064 snap=31fa0759b6c9
6 restart 1 (96) mem=b23cc5fc3064 snap=4b9c24e03f29
7 line 46fa4700330f mem=b23cc5fc3064 snap=4b9c24e03f29
8 admit 1.0@root/a/c+3 mem=dda1ea768111 snap=0089ade43b68
9 complete 0.3 done 6/3/0 mem=62b2d25b90d6 snap=dbaaf9de77b1
10 reload applied=2 refusals=0 mem=62b2d25b90d6 snap=84896c5ace70
11 extend 0.1 done 0/0/0 mem=24750f62627a snap=a7f32a835ac3
12 reload applied=8 refusals=0 mem=a812341aa066 snap=662223594c04
13 acquire 1.1@root/b/a/b+4 mem=7319b0697c1a snap=733adecfff71
14 admit 1.2@root/a/a/a+2 mem=a8d333ea522d snap=35bd3728003a
15 complete 0.0 done 3/0/0 mem=a8d333ea522d snap=b736953b995a
16 acquire 1.3@root/b/a/f+2 mem=d117925d5699 snap=ea40cb958e79
17 acquire 1.4@root/b/a/f+3 mem=4738fb8fdf3d snap=6473752a15e2
18 line e8123df92406 mem=4738fb8fdf3d snap=6473752a15e2
19 reload applied=4 refusals=0 mem=17a75163d9d2 snap=993b0687791f
20 admit 1.5@root/a/b+3 mem=41162c5dfd5f snap=309a19a40e4c
21 acquire 1.6@root/b/a/f+4 mem=2b7983c56053 snap=387cf4b1ea34
22 acquire 1.7@root/c/a+2 mem=0e89076742f3 snap=6605332b66da
23 extend 1.0 done 0/0/0 mem=096885572183 snap=5b4633c1e2c8
24 preview root/c/a,root/b/a/d mem=096885572183 snap=5b4633c1e2c8
25 cancel done 0/0/0 mem=096885572183 snap=3c1b3bbf58c2
26 complete 1.5 done 6/3/0 mem=570e5585c4c3 snap=e32131c701e5
27 acquire 1.8@root/b/a/d+2 mem=21678ec0cf32 snap=67e3c0af71ea
28 acquire 1.9@root/b/a/a+1 mem=61e1716494e2 snap=7f298fec5d45
29 complete 1.1 done 6/2/0 mem=12c702196086 snap=acc0def5a9e7
30 acquire 1.10@root/b/a/d+3 mem=19601d28966f snap=7bd060ac1b54
31 acquire 1.11@root/b/a/d+4 mem=e4146d64565a snap=745a19cb323e
32 complete 1.3 done 1/0/0 mem=e4146d64565a snap=b5920711a682
33 attach x@c applied=2 mem=e4146d64565a snap=8a68505f6732
34 acquire 1.12@root/b/a/a+4 mem=f04039e576a0 snap=f4e82e6eb4c0
35 shrink 1.4 done 0/0/0 mem=f04039e576a0 snap=dc66d5db007a
36 cancel done 0/0/0 mem=f04039e576a0 snap=9aad1d7cce00
37 detach x@c applied=2 mem=f04039e576a0 snap=fe25ac72b133
38 restart 2 (96) mem=f04039e576a0 snap=75ae521730ab
39 complete 1.10 done 6/3/0 mem=41c66fce25e0 snap=c7d2a54477c2
40 shrink 1.0 done 0/0/0 mem=41c66fce25e0 snap=3766dc212732
41 complete 1.7 done 5/3/0 mem=6af72ebedad4 snap=9855a0c0c5a8
42 admit 2.0@root/a/a/d+3 mem=80ccf32c4181 snap=1f596f0daa61
43 acquire 2.1@root/b/a/c+4 mem=26315e8b5a24 snap=1c3efe86816c
44 acquire 2.2@root/b/a/d+2 mem=1f9dfcaa6c11 snap=94191f78798f
45 acquire 2.3@root/b/a/a+3 mem=bda597b93421 snap=1116c45b3512
46 acquire 2.4@root/b/a/d+2 mem=4420eaf012e6 snap=b12ec1478ab3
47 acquire 2.5@root/b/a/c+3 mem=73a67066f8c3 snap=fbb94d601840
48 acquire 2.6@root/b/a/d+2 mem=8da96d6a723c snap=89316dec1e6a
49 acquire 2.7@root/b/a/c+4 mem=8d48329bfdd3 snap=7c2f5102495f
50 acquire 2.8@root/b/a/e+3 mem=11a75b851a2e snap=6e15fd007f50
51 acquire 2.9@root/a/a/a+2 mem=9b2b4f904f8a snap=a8c7ae44e470
52 cancel done 0/0/0 mem=9b2b4f904f8a snap=438a06969555
53 acquire 2.10@root/b/a/f+4 mem=80a20b7564e9 snap=c549d78eff3b
54 complete 0.1 done 0/0/0 mem=80a20b7564e9 snap=7a1d8b24b0ef
55 acquire 2.11@root/a/c+1 mem=e5f80209f888 snap=0701df1073ba
56 complete 1.11 done 1/0/0 mem=e5f80209f888 snap=17ea5a030e2b
57 complete 1.9 done 3/2/0 mem=bab5866ece0f snap=6e81a5badb9b
58 complete 2.7 done 0/0/0 mem=bab5866ece0f snap=c6a1838f063a
59 preview root/c/a,root/c/a,root/c/a mem=bab5866ece0f snap=c6a1838f063a
60 preview root/c/a,root/c/a,root/a/c mem=bab5866ece0f snap=c6a1838f063a
61 reload applied=6 refusals=0 mem=323bff1d827b snap=663fd66c55cc
62 reload applied=6 refusals=0 mem=323bff1d827b snap=df3ff2980261
63 acquire 2.12@root/c/a+3 mem=12e6b1a82b47 snap=f734749c723b
64 acquire 2.13@root/a/c+3 mem=001c7796f5e5 snap=ffc4b779e99c
65 complete 2.12 done 4/1/0 mem=b29aac377d00 snap=fca351bf65d1
66 attach y@a applied=2 mem=b29aac377d00 snap=6bcd29f63527
67 attach y@a applied=0 mem=b29aac377d00 snap=6bcd29f63527
68 reload applied=4 refusals=0 mem=b29aac377d00 snap=910c0c9cc88a
69 admit 2.14@root/c/a+3 mem=56235a069f9d snap=9907d86275d8
70 acquire 2.15@root/c/a+4 mem=af1116e6ed52 snap=b3c6891d7cbc
71 shrink 2.4 done 0/0/0 mem=af1116e6ed52 snap=6922057ed9b8
72 preview root/b/a/d,root/b/a/c,root/b/a/e,root/c/a mem=af1116e6ed52 snap=6922057ed9b8
73 complete 2.1 done 5/1/0 mem=9fab59dd5b45 snap=2ca29fbca648
74 complete 2.14 done 2/0/0 mem=9fab59dd5b45 snap=c2b4629ec620
75 restart 3 (98) mem=9fab59dd5b45 snap=13325b0a04f4
76 attach x@a applied=2 mem=9fab59dd5b45 snap=3725a73b602a
77 shrink 1.0 done 0/0/0 mem=9fab59dd5b45 snap=ad89505281fd
78 reload applied=2 refusals=0 mem=fa0eac43b5d0 snap=c5adc7e8a23c
79 acquire 3.0@root/b/a/e+4 mem=2d0965cc6309 snap=95d321e91718
80 acquire 3.1@root/c/a+3 mem=511f2828457b snap=b140bad48910
81 acquire 3.2@root/a/!x+1 mem=dca68d8a779d snap=ed64ac42076e
82 acquire 3.3@root/a/a/c+2 mem=44f1743b516b snap=b69c51e16e78
83 acquire 3.4@root/b/a/a+1 mem=db3fd5aaa653 snap=ceb46ccd0930
84 acquire 3.5@root/c/a+3 mem=327b89b782d2 snap=74d3b45d8867
85 detach x@a applied=1 mem=327b89b782d2 snap=b2ca7da4a3c8
86 extend 2.5 done 0/0/0 mem=51485d4d6fef snap=c20b8dfccdb8
87 complete 2.10 done 6/2/0 mem=531b4c10698e snap=284939f94054
88 acquire 3.6@root/a/e+2 mem=e691ac1aa280 snap=a02ac10ef994
89 acquire 3.7@root/c/a+3 mem=a0b0e6b1cc65 snap=918c3412f1f0
90 admit 3.8@root/a/c+3 mem=d1e97e798050 snap=af099c0cd254
91 complete 1.12 done 3/0/0 mem=d1e97e798050 snap=898e96f70e67
92 acquire 3.9@root/b/a/f+3 mem=e28b5c46396b snap=be97fde3a543
93 preview root/b/a/f,root/b/a/a,root/b/a/e mem=e28b5c46396b snap=be97fde3a543
94 acquire 3.10@root/b/a/d+2 mem=f5c20796912e snap=e9da28e02116
95 acquire 3.11@root/b/a/d+2 mem=12084fa89f65 snap=d9f6293da951
96 shrink 3.11 done 0/0/0 mem=12084fa89f65 snap=fc054f849e27
97 acquire 3.12@root/b/a/e+3 mem=562ea9f43e63 snap=63c6f5557bd9
98 acquire 3.13@root/a/a/c+1 mem=89fc8e43c2e0 snap=a5bddd5d17ce
99 reload applied=4 refusals=1 mem=89fc8e43c2e0 snap=e117f8a39606
    """,
    """
0 acquire 0.0@root/c/b/b+1 mem=e2bf427c4b87 snap=6151f13036e6
1 acquire 0.1@root/f/b/a+3 mem=3b63a15a3005 snap=f016f8005118
2 acquire 0.2@root/b/b/c+1 mem=9fd2120689ba snap=0fd83b89f714
3 cancel done 0/0/0 mem=9fd2120689ba snap=48532870439b
4 extend 0.2 done 0/0/0 mem=8bdf3947f393 snap=746927b609f7
5 acquire 0.3@root/c/b/c+2 mem=d67bb0e63dce snap=08c9c43077ed
6 acquire 0.4@root/d/b/a+1 mem=d6227da63547 snap=1f1bdf882f02
7 complete 0.3 done 0/0/0 mem=d6227da63547 snap=e011240788c8
8 shrink 0.2 done 0/0/0 mem=d6227da63547 snap=c95e4380af2d
9 shrink 0.1 done 0/0/0 mem=d6227da63547 snap=88df443a6a4d
10 attach z@d applied=2 mem=d6227da63547 snap=484dda2b0931
11 acquire 0.5@root/c/b/d+4 mem=b504524dff8c snap=5e08a4196daf
12 acquire 0.6@root/f/g/a+2 mem=78158b4f46ce snap=951fd8eb5548
13 complete 0.4 done 1/0/0 mem=78158b4f46ce snap=e9bafa16427f
14 acquire 0.7@root/d/a/a+1 mem=7e181e1893fd snap=df55d3ae117e
15 admit 0.8@root/c/b/c+3 mem=0f04541e09f0 snap=633c19c466a9
16 acquire 0.9@root/f/e+2 mem=d61709297992 snap=cdbb0b19040e
17 extend 0.6 done 0/0/0 mem=1d0570575aaf snap=ad1a1d5f2a93
18 acquire 0.10@root/b/b/c+1 mem=afdaaa452582 snap=2cbb514c56e2
19 line 7bd765e644cf mem=afdaaa452582 snap=2cbb514c56e2
20 complete 0.10 done 0/0/0 mem=afdaaa452582 snap=915cc57e93fb
21 acquire 0.11@root/a+1 mem=afdaaa452582 snap=06afc37c40d2
22 preview root/b/a,root/d/b/b,root/c/c/f mem=afdaaa452582 snap=06afc37c40d2
23 acquire 0.12@root/b/a+4 mem=fa97df7621a2 snap=bf675a20dcd1
24 line 4d3a0c060cb5 mem=fa97df7621a2 snap=bf675a20dcd1
25 admit 0.13@root/f/h+3 mem=59a0be25895e snap=5e36a1df5732
26 shrink 0.2 done 0/0/0 mem=59a0be25895e snap=bb1710e1ba5f
27 detach z@d applied=2 mem=a255f5d4cf0e snap=f48551fc3ad1
28 acquire 0.14@root/c/a+3 mem=520898d66ef0 snap=c176fe8b2637
29 acquire 0.15@root/d/b/b+2 mem=5089ab651c24 snap=4dc5a3e1b442
30 acquire 0.16@root/c/c/f+2 mem=e8c30a2f68d1 snap=4e358d4efb4e
31 reload applied=7 refusals=0 mem=e8c30a2f68d1 snap=903734e7710e
32 preview root/d/a/a,root/a mem=e8c30a2f68d1 snap=903734e7710e
33 acquire 0.17@root/b/b/a+2 mem=a96ec7d195d1 snap=96219ef19000
34 extend 0.6 done 0/0/0 mem=c0ceb9355a8a snap=e51670913cc6
35 complete 0.2 done 3/2/0 mem=9d0dd68067c2 snap=90fc28c92775
36 acquire 0.18@root/d/a/a+2 mem=0f2103c77204 snap=ed43b341f12f
37 acquire 0.19@root/a+2 mem=b5ce337571cc snap=e79b99d5dedb
38 line 1b698a548fb4 mem=b5ce337571cc snap=e79b99d5dedb
39 acquire 0.20@root/c/c/c+2 mem=721d1e530654 snap=c3d3c85216e3
40 preview root/d/b/b,root/f/a/a mem=721d1e530654 snap=c3d3c85216e3
41 cancel done 0/0/0 mem=721d1e530654 snap=aa9730515c06
42 acquire 0.21@root/f/a/b+1 mem=2f9d59152df3 snap=501889fe417e
43 attach x@f applied=2 mem=2f9d59152df3 snap=95e934ee7c25
44 complete 0.8 done 1/0/0 mem=2f9d59152df3 snap=086c23ef88a3
45 acquire 0.22@root/c/b/f+4 mem=d45eab1c209a snap=6158fec2c083
46 acquire 0.23@root/d/a/c+4 mem=d3cd39976fcf snap=3b3cae0eb87b
47 acquire 0.24@root/f/a/a+2 mem=b9297491f91d snap=69622d21a03c
48 complete 0.21 done 4/3/0 mem=430297baf35a snap=8023b9c37852
49 line 7663aa27c762 mem=430297baf35a snap=8023b9c37852
50 complete 0.20 done 4/2/0 mem=eb8139f2af84 snap=4fcdd0108b88
51 complete 0.12 done 6/2/0 mem=4762925c70cf snap=d83ef6b9d2c4
52 acquire 0.25@root/c/b/e+2 mem=29cf41ad7587 snap=b7f321659ebb
53 acquire 0.26@root/e+1 mem=926e3cbffe20 snap=c2f8bab861ce
54 acquire 0.27@root/d/b/b+1 mem=30435319b023 snap=7d29e212d770
55 complete 0.17 done 2/0/0 mem=30435319b023 snap=f9aa54e87d96
56 detach x@f applied=2 mem=5d3343f59c3d snap=68ad4b074fa3
57 complete 0.13 done 3/0/0 mem=5d3343f59c3d snap=c30e7e24f691
58 cancel done 0/0/0 mem=5d3343f59c3d snap=e2aee57e3b8a
59 shrink 0.14 done 0/0/0 mem=5d3343f59c3d snap=097a9b38c7b2
60 acquire 0.28@root/d/b/b+1 mem=a9cbb6485d46 snap=658d18c23879
61 complete 0.14 done 1/0/0 mem=a9cbb6485d46 snap=e3a9c5d5d142
62 extend 0.19 done 0/0/0 mem=1352db73f929 snap=820bb509f25d
63 shrink 0.9 done 0/0/0 mem=1352db73f929 snap=bd1bfb54c817
64 complete 0.6 done 6/0/0 mem=1352db73f929 snap=2541fe8afc85
65 preview root/d/b/b,root/c/b/b,root/f/b/a,root/c/b/b mem=1352db73f929 snap=2541fe8afc85
66 acquire 0.29@root/c/b/b+3 mem=08c5b213b562 snap=049345fe7720
67 reload applied=2 refusals=0 mem=08c5b213b562 snap=780f7fc4d729
68 acquire 0.30@root/f/c+3 mem=62b0763b59a1 snap=db5bf3613435
69 acquire 0.31@root/d/a/b+3 mem=91e6217528e9 snap=dbc6ef98733e
70 acquire 0.32@root/c/a+3 mem=f28ae8be5268 snap=c6340323c7b0
71 reload applied=6 refusals=0 mem=a19cf2bb44bd snap=30b25983a32b
72 complete 0.11 done 2/1/0 mem=a8ea45fc4768 snap=ad6cdea1a6d1
73 complete 0.16 done 2/0/0 mem=a8ea45fc4768 snap=037543a0680f
74 acquire 0.33@root/f/i+1 mem=ec6e87bdf1e2 snap=282aefdeffa2
75 complete 0.5 done 4/0/0 mem=ec6e87bdf1e2 snap=73bf4d685cf3
76 acquire 0.34@root/f/b/a+2 mem=3a29cabacef3 snap=738678225487
77 complete 0.28 done 4/3/0 mem=be33a7212630 snap=b4c772b68035
78 complete 0.31 done 5/2/0 mem=696bf8fa6a2b snap=c2bd01ca620b
79 reload applied=4 refusals=0 mem=696bf8fa6a2b snap=ba7d0838d4ae
80 admit 0.35@root/c/c/g+3 mem=09abb92323d7 snap=dd9b148fbab0
81 admit 0.36@root/c/b/c+3 mem=337af37eb13b snap=17c4b83a51d1
82 restart 1 (96) mem=337af37eb13b snap=27b6dab3a194
83 acquire 1.0@root/f/h+4 mem=5a54cc70d505 snap=11d14059f6e5
84 admit 1.1@root/c/c/f+1 mem=c86882a555e7 snap=8f6f6474d23d
85 shrink 0.1 done 0/0/0 mem=c86882a555e7 snap=1519bf24b8ed
86 shrink 0.32 done 0/0/0 mem=c86882a555e7 snap=dac744ea9976
87 acquire 1.2@root/e+1 mem=4505f1f9a943 snap=cb7a2e154975
88 acquire 1.3@root/b/b/a+2 mem=ec2a9af70296 snap=6f9fb87e5339
89 attach z@d applied=2 mem=ec2a9af70296 snap=8d3422a2502e
90 complete 0.30 done 5/2/0 mem=8521a0bd2f19 snap=d155442c45a7
91 acquire 1.4@root/b/b/a+4 mem=af605fad7c2f snap=7a879a8ceff8
92 attach z@f/g applied=2 mem=af605fad7c2f snap=73334859e5a3
93 complete 0.26 done 1/0/0 mem=af605fad7c2f snap=dbb8d42823a3
94 acquire 1.5@root/f/d+4 mem=d131975e8e3e snap=5f31c19e96e0
95 acquire 1.6@root/c/b/b+4 mem=7df64e6d36f2 snap=d9c60005790b
96 restart 2 (97) mem=7df64e6d36f2 snap=726ef70229f3
97 acquire 2.0@root/e+1 mem=5a9230570ded snap=50d527ddddc1
98 extend 2.0 done 0/0/0 mem=b314b0708e21 snap=08d7bcd20411
99 reload applied=4 refusals=0 mem=f9fced58dcb2 snap=be8bc2730f7e
    """,
    """
0 attach y@a applied=2 mem=8c132552e765 snap=e6c0a38f0a88
1 acquire 0.0@root/b+1 mem=04ce5d8a7277 snap=d8fde519353a
2 attach y@a applied=0 mem=04ce5d8a7277 snap=d8fde519353a
3 complete 0.0 done 5/4/0 mem=4bc928e83316 snap=6d6184dab7e9
4 acquire 0.1@root/a/a+2 mem=a6446953afd8 snap=396819ec89fb
5 acquire 0.2@root/a/!y+4 mem=6ecef19dacac snap=d875ec122f54
6 cancel done 0/0/0 mem=6ecef19dacac snap=0957a82be054
7 extend 0.1 done 0/0/0 mem=6ecef19dacac snap=22319c60255e
8 acquire 0.3@root/a/c/c+4 mem=d81fc4b6d956 snap=aa37ad80ecf7
9 complete 0.1 done 1/0/0 mem=d81fc4b6d956 snap=3ec89c2fcace
10 complete 0.3 done 1/0/0 mem=d81fc4b6d956 snap=9654fa35fe48
11 admit 0.4@root/a/c/a+3 mem=30155a40d7f5 snap=141d828c1d82
12 preview root/a/a,root/a/b mem=30155a40d7f5 snap=141d828c1d82
13 admit 0.5@root/a/a+3 mem=0b43f841d0e0 snap=c19ffe3e1ac1
14 restart 1 (97) mem=0b43f841d0e0 snap=51b1557be969
15 complete 0.5 done 6/3/0 mem=9e31e350be5b snap=671feb7f3d50
16 acquire 1.0@root/a/!y+2 mem=066ad469f2e9 snap=8baa1b4ba790
17 line b503310ffe4e mem=066ad469f2e9 snap=8baa1b4ba790
18 cancel done 0/0/0 mem=066ad469f2e9 snap=aa82cc3801ca
19 acquire 1.1@root/a/b+2 mem=8790438fa7c8 snap=bf3d6c1b5289
20 acquire 1.2@root/a/b+2 mem=bd3bc65208a5 snap=fcbaebbeb1c4
21 reload applied=2 refusals=0 mem=bd3bc65208a5 snap=fee32779e689
22 acquire 1.3@root/a/b+2 mem=2e2de5801506 snap=31993491b68f
23 complete 1.0 done 5/3/0 mem=c9deb113db77 snap=a0f8ade3d651
24 acquire 1.4@root/a/a+3 mem=e5cc78341a52 snap=e2eaf97dde38
25 acquire 1.5@root/a/a+1 mem=191000a4d791 snap=e2247fdda52e
26 acquire 1.6@root/a/a+3 mem=1e4cb43f504e snap=923e72cec5d3
27 line ef4fbfd28af1 mem=1e4cb43f504e snap=923e72cec5d3
28 line 7c9d75efcc1a mem=1e4cb43f504e snap=923e72cec5d3
29 acquire 1.7@root/a/c/a+2 mem=a0c16e03605c snap=b7cc4ae2ad4d
30 acquire 1.8@root/a/!y+2 mem=a5347f73710f snap=f7f95a6760fb
31 complete 1.7 done 2/0/0 mem=a5347f73710f snap=ae53d7f87d1f
32 complete 1.1 done 4/2/0 mem=856a1f7cd80a snap=d3487502d0c5
33 complete 1.8 done 0/0/0 mem=856a1f7cd80a snap=ab5ccc18dacb
34 cancel done 0/0/0 mem=856a1f7cd80a snap=9b9cbefd5cb2
35 line f87137740c4e mem=856a1f7cd80a snap=9b9cbefd5cb2
36 admit 1.9@root/a/c/b+2 mem=b2e61da146b7 snap=9f9df96ce2a1
37 cancel done 0/0/0 mem=b2e61da146b7 snap=4833a05cf88f
38 complete 1.2 done 6/4/0 mem=43f40a3b807e snap=8282a8eaa6a6
39 acquire 1.10@root/a/a+3 mem=7e8b45759ddd snap=4c295fc31e9c
40 admit 1.11@root/a/c/b+3 mem=20152fa106ae snap=19f4d673c806
41 preview root/a/a,root/a/a,root/a/c/b mem=20152fa106ae snap=19f4d673c806
42 line d4b3682315b9 mem=20152fa106ae snap=19f4d673c806
43 reload applied=4 refusals=0 mem=20152fa106ae snap=a96600296a89
44 acquire 1.12@root/a/b+1 mem=9dd7c0016276 snap=a400416cc03f
45 acquire 1.13@root/a/!y+4 mem=e0e4504098e9 snap=ce6495a2ec61
46 line 73de59586284 mem=e0e4504098e9 snap=ce6495a2ec61
47 cancel done 0/0/0 mem=e0e4504098e9 snap=5d2677fa6b96
48 acquire 1.14@root/a/c/f+2 mem=98bf6dd3baf4 snap=385bc070eb86
49 complete 1.6 done 6/3/0 mem=de3c89673643 snap=fc6a7636c78b
50 acquire 1.15@root/a/a+1 mem=e87bfa50955b snap=f994775b6154
51 admit 1.16@root/a/c/c+1 mem=e009316aedc2 snap=8aca6dc32f06
52 acquire 1.17@root/a/a+2 mem=7b65581f47e7 snap=61fa29712383
53 acquire 1.18@root/a/a+4 mem=ac91af6653c9 snap=8c600c8e2070
54 cancel done 0/0/0 mem=ac91af6653c9 snap=5d118202dd9c
55 cancel done 0/0/0 mem=ac91af6653c9 snap=5f0c75c00567
56 acquire 1.19@root/a/c/c+4 mem=43f696f05763 snap=58b46f1a3429
57 extend 1.13 done 0/0/0 mem=f4feaf5fa227 snap=6e8094d7a75b
58 reload applied=2 refusals=0 mem=f4feaf5fa227 snap=a3aad0c0431f
59 extend 1.13 done 0/0/0 mem=bc7caa7c0ed5 snap=6424bf6a8bc7
60 acquire 1.20@root/b+2 mem=c261970aa616 snap=44e8dd2b41f1
61 complete 1.12 done 6/5/0 mem=7703e282c4a6 snap=a0529870c8c4
62 shrink 1.13 done 0/0/0 mem=7703e282c4a6 snap=ec66e4c1a4be
63 complete 1.17 done 1/0/0 mem=7703e282c4a6 snap=db2dab96c761
64 preview root/a/c/g,root/b,root/a/c/b mem=7703e282c4a6 snap=db2dab96c761
65 complete 1.13 done 2/0/0 mem=7703e282c4a6 snap=721e1b548c5b
66 cancel done 0/0/0 mem=7703e282c4a6 snap=3194b33585c8
67 attach y@a applied=0 mem=7703e282c4a6 snap=3194b33585c8
68 cancel done 0/0/0 mem=7703e282c4a6 snap=667cb6702266
69 preview root/a/c/g mem=7703e282c4a6 snap=667cb6702266
70 acquire 1.21@root/a/c/c+3 mem=095295f63b76 snap=9b7d310873a5
71 admit 1.22@root/a/c/c+3 mem=e188dc68e590 snap=f108cf31dc64
72 acquire 1.23@root/a/c/g+1 mem=ea3bdd8327fb snap=e07c604df03d
73 acquire 1.24@root/a/!y+1 mem=fe529715139b snap=0df7aa862957
74 extend 1.22 done 0/0/0 mem=e5a2952e88ac snap=0cb76ae623af
75 admit 1.25@root/a/c/f+3 mem=4bffd19b22e2 snap=cf991d15be26
76 preview root/b,root/b,root/a/c/g,root/a/c/g mem=4bffd19b22e2 snap=cf991d15be26
77 cancel done 0/0/0 mem=4bffd19b22e2 snap=10ab55af235e
78 complete 1.9 done 4/2/0 mem=54e038d07d20 snap=bd6c5796d691
79 complete 1.15 done 3/2/0 mem=eb5743ce2163 snap=88a122eae6c1
80 acquire 1.26@root/b+2 mem=4814d6bcd627 snap=25f722e10820
81 complete 1.24 done 5/4/0 mem=fa3819033d11 snap=9b472a679804
82 extend 1.25 done 0/0/0 mem=e3cd78f908c3 snap=4c377f271825
83 restart 2 (96) mem=e3cd78f908c3 snap=e4a85168190b
84 acquire 2.0@root/a/a+2 mem=8d9fddc14590 snap=bd9ab00633e4
85 complete 2.0 done 0/0/0 mem=8d9fddc14590 snap=044c6c71b496
86 reload applied=15 refusals=7 mem=f11b3ab413f9 snap=e677adb85061
87 acquire 2.1@root/b+1 mem=a08ee5bee24a snap=ee42e6d456d6
88 cancel done 0/0/0 mem=a08ee5bee24a snap=6a2121d26040
89 cancel done 0/0/0 mem=a08ee5bee24a snap=4def12b881b0
90 acquire 2.2@root/b+2 mem=7f81336887c4 snap=e936fd5eaeb7
91 complete 1.22 done 4/0/0 mem=7f81336887c4 snap=0c7a33d97403
92 acquire 2.3@root/c+2 mem=b3b549d71bee snap=47a1b0eac9a4
93 acquire 2.4@root/c+4 mem=7d53d4dfbd95 snap=b0fa0bf02881
94 acquire 2.5@root/b+4 mem=2aefb2dcd102 snap=803f3cf97743
95 complete 2.5 done 2/0/0 mem=2aefb2dcd102 snap=accc801fb54b
96 complete 2.2 done 4/2/0 mem=6c95f9aa98a4 snap=bbf2b4c0e1ab
97 acquire 2.6@root/c+3 mem=8504214a749e snap=0cc3fbe5e781
98 restart 3 (96) mem=8504214a749e snap=7413782997d5
99 complete 1.23 done 1/3/3 mem=8504214a749e snap=9661d253f217
    """,
    """
0 reload applied=6 refusals=0 mem=8c132552e765 snap=84a27a71f023
1 acquire 0.0@root/b/a+1 mem=5223b545ee64 snap=387a30e99164
2 churn none mem=5223b545ee64 snap=387a30e99164
3 preview root/h,root/h mem=5223b545ee64 snap=387a30e99164
4 churn none mem=5223b545ee64 snap=387a30e99164
5 complete 0.0 done 1/0/0 mem=5223b545ee64 snap=a2b3a93942f8
6 churn none mem=5223b545ee64 snap=a2b3a93942f8
7 admit 0.1@root/a+3 mem=37e5e65cadf1 snap=9f39bac4ccaf
8 shrink 0.1 done 0/0/0 mem=37e5e65cadf1 snap=b7e0b6415248
9 acquire none-waiting mem=37e5e65cadf1 snap=b7e0b6415248
10 acquire 0.2@root/h+4 mem=49d68172b9fd snap=9168583a0552
11 acquire 0.3@root/h+2 mem=50400012da93 snap=155d7664c46d
12 acquire none-waiting mem=50400012da93 snap=155d7664c46d
13 acquire none-waiting mem=50400012da93 snap=155d7664c46d
14 complete 0.3 done 4/2/0 mem=332db65597c5 snap=76271e6d7fbc
15 churn none mem=332db65597c5 snap=76271e6d7fbc
16 acquire 0.4@root/b/a+2 mem=d8e6611d06a5 snap=414ed16c6ad1
17 churn none mem=d8e6611d06a5 snap=414ed16c6ad1
18 acquire 0.5@root/h+1 mem=5e3a2cbe8bc4 snap=b37c2ab10415
19 acquire 0.6@root/h+1 mem=f5eb1589a6f5 snap=abe711baec5b
20 complete 0.6 done 1/0/0 mem=f5eb1589a6f5 snap=7aa8686e41c8
21 shrink 0.2 done 0/0/0 mem=f5eb1589a6f5 snap=275e91d41121
22 admit 0.7@root/b/a+1 mem=000f6af28e1a snap=c64a2bd198b2
23 complete 0.4 done 0/0/0 mem=000f6af28e1a snap=30b03eb19895
24 extend 0.5 done 0/0/0 mem=743a427d4d3d snap=31e07909cb84
25 acquire 0.8@root/a+1 mem=642fca7e443e snap=bb17e3d703de
26 acquire none-waiting mem=642fca7e443e snap=bb17e3d703de
27 shrink 0.5 done 0/0/0 mem=642fca7e443e snap=ca872054b9f0
28 admit 0.9@root/b/a+3 mem=f34906a73fd2 snap=d8684702c7b5
29 acquire 0.10@root/b/a+2 mem=52901b2826f9 snap=622545465540
30 restart 1 (98) mem=52901b2826f9 snap=e82f03bf3f21
31 reload applied=4 refusals=0 mem=52901b2826f9 snap=2def3395298f
32 acquire 1.0@root/h+4 mem=fd0f642a2044 snap=407295ab8ba8
33 acquire 1.1@root/h+4 mem=bbf0bbae0c1e snap=743e38138be5
34 acquire 1.2@root/a+2 mem=8331cd08522d snap=8b013e9120e3
35 complete 0.2 done 3/0/0 mem=8331cd08522d snap=3b53df1ba887
36 reload applied=4 refusals=2 mem=8331cd08522d snap=1f4a414dc1b3
37 acquire 1.3@root/a+4 mem=9bfd634f3e1b snap=1db4a7a5e5e1
38 preview root/a mem=9bfd634f3e1b snap=1db4a7a5e5e1
39 acquire 1.4@root/a+4 mem=1d2ee7213f64 snap=4d885b54c6d5
40 line f6288db0421a mem=1d2ee7213f64 snap=4d885b54c6d5
41 acquire none-waiting mem=1d2ee7213f64 snap=4d885b54c6d5
42 acquire 1.5@root/h+3 mem=5af0990c1b38 snap=e573e13ea985
43 acquire 1.6@root/f+4 mem=37b8bd4d06eb snap=d19979f5b8e9
44 complete 0.7 done 1/5/5 mem=37b8bd4d06eb snap=5bd68b4b5086
45 complete 0.5 done 4/3/0 mem=0521449560de snap=c6df0b723f86
46 shrink 1.1 done 0/0/0 mem=0521449560de snap=ae54ac2a3058
47 admit none-waiting mem=0521449560de snap=ae54ac2a3058
48 acquire 1.7@root/a+3 mem=21bc7dc8d910 snap=803e35fefe37
49 extend 0.8 done 0/0/0 mem=29508cd51f79 snap=92930dae2313
50 complete 0.1 done 1/0/0 mem=29508cd51f79 snap=12fda566251a
51 restart 2 (99) mem=29508cd51f79 snap=7e7b745ac6a5
52 reload applied=4 refusals=2 mem=29508cd51f79 snap=c43489e8b374
53 shrink 0.9 done 0/0/0 mem=29508cd51f79 snap=8e5b1767e5b6
54 extend 1.5 done 0/0/0 mem=5e45fe53d7ba snap=b5782389e80a
55 cancel done 0/0/0 mem=5e45fe53d7ba snap=102a6fabab5a
56 acquire 2.0@root/a+4 mem=a2b999e59bac snap=eb4d6c73357c
57 complete 1.6 done 5/1/0 mem=7fa289549145 snap=0ae146602510
58 extend 1.4 done 0/0/0 mem=6b19b9815e95 snap=337b8282b36a
59 cancel done 0/0/0 mem=6b19b9815e95 snap=13b2c953c9fa
60 complete 1.2 done 6/4/0 mem=07fa173837e7 snap=45f1d66362bb
61 complete 0.9 done 2/4/4 mem=07fa173837e7 snap=c1cbe030c5e6
62 acquire 2.1@root/a+4 mem=cfa7dd01ec98 snap=d5e04643a8a7
63 restart 3 (99) mem=cfa7dd01ec98 snap=693d3ea90bf2
64 churn none mem=cfa7dd01ec98 snap=693d3ea90bf2
65 acquire 3.0@root/f+1 mem=50e3d456e998 snap=89fb395d4830
66 complete 1.7 done 3/0/0 mem=50e3d456e998 snap=4bd0e57ea1ba
67 reload applied=4 refusals=2 mem=50e3d456e998 snap=e34f4b2a2213
68 shrink 2.0 done 0/0/0 mem=50e3d456e998 snap=3989bb0ba792
69 preview root/h,root/f mem=50e3d456e998 snap=3989bb0ba792
70 acquire 3.1@root/f+2 mem=34c5bfe477c3 snap=c6e93e67805c
71 complete 2.0 done 4/1/0 mem=8974bc270054 snap=823e443cc0d3
72 acquire 3.2@root/h+2 mem=dd5f7f2c408c snap=55b229f1b403
73 churn none mem=dd5f7f2c408c snap=55b229f1b403
74 extend 0.10 PathDraining(edge=AttachmentId(value=root/b@4:1#0)) mem=dd5f7f2c408c snap=55b229f1b403
75 acquire 3.3@root/a+1 mem=5be67a5adcb9 snap=22d55150f9e5
76 reload applied=4 refusals=2 mem=5be67a5adcb9 snap=ae356eabf6e5
77 complete 3.3 done 5/4/0 mem=83cae679ea3b snap=c72a816b1ead
78 line 4effc9bc6fb1 mem=83cae679ea3b snap=c72a816b1ead
79 churn none mem=83cae679ea3b snap=c72a816b1ead
80 acquire 3.4@root/c+1 mem=9d26523cd9b3 snap=42ad0a3000d2
81 reload applied=1 refusals=3 mem=9d26523cd9b3 snap=314bd5bdec97
82 cancel done 0/0/0 mem=9d26523cd9b3 snap=df3394ae2282
83 preview root/h,root/e,root/f,root/e mem=9d26523cd9b3 snap=df3394ae2282
84 acquire 3.5@root/h+2 mem=556d359f9c49 snap=9b420b542de6
85 acquire 3.6@root/e+1 mem=dbf0088270c4 snap=90a1e0d0c44f
86 acquire 3.7@root/f+1 mem=1109d24778c6 snap=f7b84a2a81bb
87 acquire 3.8@root/f+4 mem=00064238ca54 snap=e8f1ef5b6e6f
88 complete 3.5 done 1/0/0 mem=00064238ca54 snap=a001894f8536
89 acquire 3.9@root/f+4 mem=ac487d3ec9bf snap=d6f5d8f6c1c5
90 acquire 3.10@root/h+2 mem=fb7de843451e snap=b6fe58b4f0f4
91 complete 3.4 done 5/4/0 mem=724e5272b532 snap=04b2323a1ca9
92 churn none mem=724e5272b532 snap=04b2323a1ca9
93 admit 3.11@root/h+1 mem=dcfe62fb8604 snap=e8682e95b951
94 acquire 3.12@root/f+4 mem=bb03d2acae04 snap=cbe73820918f
95 complete 3.10 done 6/4/0 mem=ef2c6cb1f422 snap=900e6b135df8
96 cancel done 0/0/0 mem=ef2c6cb1f422 snap=86328ae19010
97 churn none mem=ef2c6cb1f422 snap=86328ae19010
98 churn none mem=ef2c6cb1f422 snap=86328ae19010
99 acquire 3.13@root/e+3 mem=248a29bb0350 snap=094f58e41f72
    """,
    """
0 attach y@d/c applied=2 mem=8c132552e765 snap=fef7fadb5c1d
1 attach y@d/c applied=0 mem=8c132552e765 snap=fef7fadb5c1d
2 reload applied=20 refusals=0 mem=8c132552e765 snap=8f97b9cf4de1
3 acquire 0.0@root/b+1 mem=e72db3ef0db8 snap=0ee28d86e219
4 acquire 0.1@root/c+2 mem=1bc7cb4fe8b2 snap=5ca278ddc4e3
5 acquire 0.2@root/a+3 mem=1d9be77a2bd5 snap=5cf80cf45f2a
6 complete 0.2 done 1/0/0 mem=1d9be77a2bd5 snap=d404e41cfc15
7 cancel done 0/0/0 mem=1d9be77a2bd5 snap=f08b6567d314
8 cancel done 0/0/0 mem=1d9be77a2bd5 snap=0eb2d503e51e
9 extend none mem=1d9be77a2bd5 snap=0eb2d503e51e
10 acquire 0.3@root/d/a+3 mem=9ac5a9e5be09 snap=1aaf65c16a5e
11 acquire 0.4@root/d/c/c+1 mem=ac486416b0bc snap=68e9392f1a94
12 preview root/b,root/b,root/d/c/b,root/d/a mem=ac486416b0bc snap=68e9392f1a94
13 complete 0.3 done 2/0/0 mem=ac486416b0bc snap=dad1afd5e93f
14 detach y@d/c applied=2 mem=285f20bc1514 snap=96ff97853691
15 line b616b7ee1ba3 mem=285f20bc1514 snap=96ff97853691
16 attach z@d/c applied=2 mem=285f20bc1514 snap=c94852616b91
17 cancel done 0/0/0 mem=285f20bc1514 snap=86faae1f2e69
18 acquire 0.5@root/d/c/a+1 mem=8fe5cdf356ba snap=9898801d687e
19 acquire 0.6@root/d/c/c+3 mem=813751161091 snap=208a387b6d54
20 reload applied=6 refusals=0 mem=34aa5e36f5e3 snap=0541afea5a17
21 complete 0.5 done 0/0/0 mem=34aa5e36f5e3 snap=3fe5f65bd5aa
22 complete 0.6 done 0/0/0 mem=34aa5e36f5e3 snap=0c4bdbd466c0
23 acquire 0.7@root/c+4 mem=f6a7efed5fac snap=14f3b89e8364
24 reload applied=4 refusals=0 mem=f4ba1cba7157 snap=735c6d5c936a
25 reload applied=2 refusals=0 mem=f4ba1cba7157 snap=faa1f090207c
26 line 69108b12309d mem=f4ba1cba7157 snap=faa1f090207c
27 acquire 0.8@root/d/c/a+2 mem=686c765b185b snap=2956e77a0aec
28 line e0b75333973b mem=686c765b185b snap=2956e77a0aec
29 complete 0.7 done 3/0/0 mem=686c765b185b snap=220f22d67e77
30 detach z@d/c applied=2 mem=fb17be8f47ac snap=cb59728a92ba
31 complete 0.8 done 3/1/0 mem=3477acf2edb1 snap=cdbcc082c038
32 acquire 0.9@root/a+2 mem=cecfc682117f snap=171301f88aae
33 complete 0.9 done 1/0/0 mem=cecfc682117f snap=d72866fa999d
34 acquire 0.10@root/a+4 mem=049e1c08b540 snap=afcc4d7f1915
35 acquire 0.11@root/a+4 mem=c3e09c72496e snap=4172911032c5
36 shrink 0.11 done 0/0/0 mem=c3e09c72496e snap=22d1b5841cf7
37 complete 0.10 done 1/0/0 mem=c3e09c72496e snap=16f087948c09
38 attach x@d/c applied=2 mem=c3e09c72496e snap=50de60f10daa
39 reload applied=2 refusals=0 mem=c3e09c72496e snap=89647db95135
40 acquire 0.12@root/a+2 mem=d7485c8a6e7a snap=e462325649aa
41 acquire 0.13@root/b+2 mem=be3b6862c3a2 snap=c24a63964d54
42 shrink 0.12 done 0/0/0 mem=be3b6862c3a2 snap=556a145e4092
43 reload applied=4 refusals=0 mem=2b99123c4541 snap=a6f8e036113f
44 admit 0.14@root/a+3 mem=f997fba61e95 snap=f61c52397a55
45 acquire 0.15@root/e+1 mem=1003bf4ecf47 snap=71f75c2c6b48
46 detach x@d/c applied=2 mem=1003bf4ecf47 snap=9bf1d2c39483
47 acquire 0.16@root/b+1 mem=c10c34d5a359 snap=5986ddfbcee0
48 acquire 0.17@root/e+2 mem=2f3fbf8f9e99 snap=133f63eeb5fa
49 acquire 0.18@root/h+1 mem=32851967b0dd snap=afa1ae98f1c0
50 preview root/b mem=32851967b0dd snap=afa1ae98f1c0
51 complete 0.17 done 3/1/0 mem=730b98634bd1 snap=3203ac4a6cc6
52 acquire 0.19@root/b+2 mem=fd3303536c22 snap=83c0d2d4bdf4
53 complete 0.15 done 6/5/0 mem=c1d1c7cdc20b snap=731559fc94fd
54 cancel done 0/0/0 mem=c1d1c7cdc20b snap=c0e05378fabb
55 admit 0.20@root/d/c/b+1 mem=1fc045fa357e snap=3aa3ebafb4ae
56 acquire 0.21@root/d/c/a+1 mem=6b6f285b1186 snap=99eeb9005782
57 line 5701a94bdc1b mem=6b6f285b1186 snap=99eeb9005782
58 extend 0.13 done 0/0/0 mem=19e9334e47ce snap=d0f29e5df944
59 reload applied=4 refusals=0 mem=19e9334e47ce snap=c4375e8a0cba
60 acquire 0.22@root/c+4 mem=aeb9d65a3a0d snap=f5672653e60f
61 acquire 0.23@root/d/a+1 mem=9b63b451531b snap=0d7e8333cca1
62 complete 0.21 done 0/0/0 mem=9b63b451531b snap=a78977731c82
63 line d297846573dc mem=9b63b451531b snap=a78977731c82
64 complete 0.20 done 2/1/0 mem=e24ec2dd92c3 snap=bcd3709dd1d2
65 complete 0.11 done 4/1/0 mem=7b5173b48d06 snap=84cc315c5474
66 cancel done 0/0/0 mem=7b5173b48d06 snap=16a0d2f59573
67 complete 0.22 done 1/0/0 mem=7b5173b48d06 snap=9683756daf0a
68 acquire 0.24@root/i+3 mem=26da2e3a6317 snap=20086ed36436
69 complete 0.12 done 6/5/0 mem=343ad90634db snap=f6ad796c06ec
70 complete 0.16 done 4/3/0 mem=a047c22b8305 snap=8c09ce3265fa
71 acquire 0.25@root/h+4 mem=4f5666de2ea0 snap=d949ad68db78
72 shrink 0.25 done 0/0/0 mem=4f5666de2ea0 snap=a1c49b2096d3
73 acquire 0.26@root/c+3 mem=113c10e07b88 snap=89491d5eb8ad
74 acquire 0.27@root/f+1 mem=3170592dd235 snap=095b54a5bf32
75 acquire 0.28@root/c+4 mem=7778a38bfaf4 snap=aa89c50a1f3c
76 line d98e75296178 mem=7778a38bfaf4 snap=aa89c50a1f3c
77 cancel done 0/0/0 mem=7778a38bfaf4 snap=1c25b3315e82
78 acquire 0.29@root/f+4 mem=7778a38bfaf4 snap=c251143b86f2
79 acquire 0.30@root/d/c/b+2 mem=28f9ff03032b snap=b013dddeb1aa
80 acquire 0.31@root/c+3 mem=155558a9ddc5 snap=77dde4a3d927
81 complete 0.14 done 1/0/0 mem=155558a9ddc5 snap=e36ed6b09d81
82 cancel done 0/0/0 mem=155558a9ddc5 snap=f6ee8e005724
83 complete 0.30 done 1/0/0 mem=155558a9ddc5 snap=b5fecc20f547
84 acquire 0.32@root/h+4 mem=5e0ab5592b33 snap=5509f8c0e2a3
85 shrink 0.24 done 0/0/0 mem=5e0ab5592b33 snap=f0bd784d6e1f
86 cancel done 0/0/0 mem=5e0ab5592b33 snap=73658dab394b
87 acquire 0.33@root/d/c/a+2 mem=308b81f4af3a snap=f38dbafacdf8
88 acquire 0.34@root/b+4 mem=bb9cb2cba856 snap=c1a781156ea1
89 acquire 0.35@root/c+1 mem=0dc96e03a642 snap=cd0e93c7f0ee
90 restart 1 (98) mem=0dc96e03a642 snap=1a5c0c1625a6
91 complete 0.35 done 6/5/0 mem=78d13584edf0 snap=67138be9cb5e
92 admit 1.0@root/b+1 mem=ac1fca7c12d0 snap=ac0929a20fad
93 acquire 1.1@root/f+3 mem=ca2efb455d99 snap=01d171b88522
94 complete 0.13 done 2/0/0 mem=ca2efb455d99 snap=ada80c17904c
95 restart 2 (96) mem=ca2efb455d99 snap=6f6410ab31d0
96 cancel done 0/0/0 mem=ca2efb455d99 snap=0a11e7731e70
97 acquire 2.0@root/b+3 mem=0592b9aa497e snap=ce32554e60a4
98 preview root/b mem=0592b9aa497e snap=ce32554e60a4
99 complete 0.33 done 0/0/0 mem=0592b9aa497e snap=c77fe9768b0b
    """,
    """
0 acquire 0.0@root/a+4 mem=8c24d2e45143 snap=205fbd4054cf
1 complete 0.0 done 0/0/0 mem=8c24d2e45143 snap=b99d5b795e19
2 churn none mem=8c24d2e45143 snap=b99d5b795e19
3 admit 0.1@root/a+3 mem=010f97de6aad snap=d407d504daa6
4 extend 0.1 done 0/0/0 mem=82c6ef888a3e snap=8b1f3bbecb5a
5 acquire 0.2@root/b+3 mem=0d73fb716c1f snap=fd790eeeb2b3
6 acquire 0.3@root/b+4 mem=8cc3bda28f19 snap=9479ae31e975
7 shrink 0.3 done 0/0/0 mem=8cc3bda28f19 snap=ae63d6ce4d22
8 restart 1 (98) mem=8cc3bda28f19 snap=c5fc03687fe3
9 line cb62f931d4e1 mem=8cc3bda28f19 snap=c5fc03687fe3
10 acquire 1.0@root/c+4 mem=5f48a6309373 snap=512ff8d4598a
11 extend 0.1 done 0/0/0 mem=54fe59078d51 snap=2c4aa2f17b67
12 complete 0.1 done 2/0/0 mem=54fe59078d51 snap=95bc5f4a2fa8
13 acquire 1.1@root/b+3 mem=4c51aefe1e43 snap=64ab85c6d3f1
14 admit 1.2@root/b+2 mem=922097850804 snap=45f868667c31
15 acquire 1.3@root/c+1 mem=45b0c018756c snap=1b0cbba156a2
16 complete 0.2 done 0/0/0 mem=45b0c018756c snap=17c2ea6dbd39
17 admit 1.4@root/b+3 mem=4f5fdba42a28 snap=d197c5c1c91f
18 extend 0.3 done 0/0/0 mem=616eea447d6a snap=d65aeb2b0170
19 complete 1.0 done 2/0/0 mem=616eea447d6a snap=8ca8d5ba16c7
20 admit 1.5@root/b+1 mem=d19019224976 snap=685260e8a261
21 acquire 1.6@root/g+3 mem=9ab6f59ab4ce snap=1ef25da98162
22 acquire 1.7@root/d/a/a+1 mem=c1cf46271946 snap=9c302d508ce1
23 cancel done 0/0/0 mem=c1cf46271946 snap=9b2efe0e1a43
24 acquire 1.8@root/g+4 mem=756330df5deb snap=18fcc2560bf1
25 acquire 1.9@root/d/a/a+3 mem=6ad847fd65a0 snap=d15627f38f5d
26 acquire 1.10@root/d/a/a+3 mem=dbcd782eaa48 snap=b63ccdb4cf1a
27 acquire 1.11@root/e+4 mem=facc854de83a snap=58a191978f7e
28 churn none mem=facc854de83a snap=58a191978f7e
29 acquire 1.12@root/e+1 mem=2c4ad7d13d30 snap=64ce08d759b3
30 acquire 1.13@root/e+1 mem=46427a712740 snap=316a3c72a40f
31 complete 1.4 done 0/0/0 mem=46427a712740 snap=dabc3559f761
32 reload applied=2 refusals=0 mem=46427a712740 snap=0a4ad0af0366
33 acquire 1.14@root/e+3 mem=45d99442649d snap=26cabf13afc1
34 acquire 1.15@root/b+2 mem=a0c757bb2bfc snap=3a9963656f42
35 reload applied=9 refusals=3 mem=b62882b55f52 snap=7688ab48e4e9
36 acquire 1.16@root/b+4 mem=b612f1643119 snap=dfe927506762
37 acquire 1.17@root/b+1 mem=58167d969a67 snap=adc0f2fd9639
38 acquire 1.18@root/e+4 mem=7d02767b6079 snap=5102474eb007
39 acquire 1.19@root/b+3 mem=9f1d879c48e0 snap=db4ba8159a56
40 restart 2 (97) mem=9f1d879c48e0 snap=d48b465630b8
41 churn none mem=9f1d879c48e0 snap=d48b465630b8
42 complete 1.6 done 6/3/0 mem=2b2f45dc9f2b snap=dfe0cb6c9764
43 extend 1.1 done 0/0/0 mem=ff9bce8bf940 snap=82cbd583a141
44 extend 1.1 done 0/0/0 mem=9b34cc4348ed snap=5648903f5bdc
45 acquire 2.0@root/a+3 mem=392a00dee5a7 snap=1f95cc390da6
46 complete 1.2 done 0/0/0 mem=392a00dee5a7 snap=bf5629009cc0
47 restart 3 (98) mem=392a00dee5a7 snap=e49b8b6cac34
48 acquire 3.0@root/a+3 mem=5a538a0c70f9 snap=805af7ecb1c6
49 churn none mem=5a538a0c70f9 snap=805af7ecb1c6
50 restart 4 (98) mem=5a538a0c70f9 snap=a6488fc0b889
51 cancel done 0/0/0 mem=5a538a0c70f9 snap=969a14b52cc7
52 acquire 4.0@root/e+4 mem=1c989c06d149 snap=4e22bcf1b401
53 restart 5 (96) mem=1c989c06d149 snap=912ec0294b13
54 acquire 5.0@root/a+1 mem=86f68b697800 snap=5dafc20ba31d
55 acquire 5.1@root/e+4 mem=1757caa19667 snap=662f51a5205e
56 acquire 5.2@root/a+1 mem=cdbc7cf58395 snap=e2b7e34e5abc
57 acquire 5.3@root/a+4 mem=23a7204020d5 snap=90d41278caad
58 preview root/c,root/c,root/c,root/e mem=23a7204020d5 snap=90d41278caad
59 extend 1.14 done 0/0/0 mem=6e8a941ede7e snap=2eb43f141926
60 preview root/c mem=6e8a941ede7e snap=2eb43f141926
61 acquire 5.4@root/g+4 mem=0b7bf230c843 snap=57e71b53d5b4
62 acquire 5.5@root/c+2 mem=03242bd315fc snap=80a032e450ae
63 acquire 5.6@root/c+3 mem=a31fe2889722 snap=24ac05154d31
64 complete 1.1 done 2/0/0 mem=a31fe2889722 snap=7c8eba9ae4bf
65 acquire 5.7@root/g+4 mem=7946e6abe29b snap=f4efb296cf97
66 complete 5.0 done 1/0/0 mem=7946e6abe29b snap=45fbaab22f9c
67 preview root/f mem=7946e6abe29b snap=45fbaab22f9c
68 extend 1.10 PathDraining(edge=AttachmentId(value=root/d@1:1#0)) mem=7946e6abe29b snap=45fbaab22f9c
69 acquire 5.8@root/f+2 mem=c87e518ca469 snap=8c6aedbbe373
70 acquire 5.9@root/e+3 mem=8adad17fdc4b snap=2553d7d8248d
71 acquire 5.10@root/b+1 mem=e85e649c50d3 snap=45a8944490f4
72 cancel done 0/0/0 mem=e85e649c50d3 snap=41c07bf4a637
73 shrink 4.0 done 0/0/0 mem=e85e649c50d3 snap=7be57a44dd01
74 acquire 5.11@root/a+1 mem=62f6eae7791e snap=37b37fdd41c1
75 reload applied=1 refusals=4 mem=62f6eae7791e snap=89156ccb2870
76 cancel done 0/0/0 mem=62f6eae7791e snap=662cb5db3c0e
77 cancel done 0/0/0 mem=62f6eae7791e snap=8651e3434941
78 complete 1.7 done 1/4/4 mem=62f6eae7791e snap=47f5d75943ff
79 reload applied=3 refusals=3 mem=62f6eae7791e snap=0ec9e6cedd67
80 acquire 5.12@root/e+2 mem=1395bb656092 snap=447c3bb90443
81 acquire 5.13@root/c+4 mem=328b24fbc012 snap=ffdaf7d2b45b
82 preview root/e,root/e,root/e,root/b mem=328b24fbc012 snap=ffdaf7d2b45b
83 complete 5.10 done 1/0/0 mem=328b24fbc012 snap=e2ed756fbada
84 acquire 5.14@root/a+2 mem=2956908de8c2 snap=1a641cb8b79f
85 churn none mem=2956908de8c2 snap=1a641cb8b79f
86 complete 5.6 done 5/2/0 mem=7d944f6422ee snap=a9a7549c56ce
87 shrink 5.8 done 0/0/0 mem=7d944f6422ee snap=c4cc77f25f90
88 shrink 3.0 done 0/0/0 mem=7d944f6422ee snap=a7bf2b59a1ec
89 acquire 5.15@root/e+1 mem=40a93b8b67bf snap=1884e8624142
90 complete 1.9 done 2/0/0 mem=40a93b8b67bf snap=892c5379a33f
91 admit 5.16@root/g+2 mem=e87e743e0753 snap=1a3e3dcd83dd
92 complete 1.18 done 6/2/0 mem=79fd5eae76c9 snap=5b3a96d61a56
93 preview root/e mem=79fd5eae76c9 snap=5b3a96d61a56
94 cancel done 0/0/0 mem=79fd5eae76c9 snap=c9ccc461e2d9
95 restart 6 (98) mem=79fd5eae76c9 snap=09c93c1de1f5
96 acquire 6.0@root/a+4 mem=1d65df16f337 snap=77bab09a3ab3
97 acquire 6.1@root/b+1 mem=42bc86666e09 snap=5e9bbcdb342d
98 extend 1.14 done 0/0/0 mem=e34114ad151b snap=6391dc819b8d
99 acquire 6.2@root/e+1 mem=72f8bd613d3c snap=350c1c43b2db
    """,
    """
0 acquire 0.0@root/b+3 mem=2a3b387cca0a snap=c8ea5993b0c9
1 complete 0.0 done 2/0/0 mem=2a3b387cca0a snap=2a0acb4b9448
2 acquire none-waiting mem=2a3b387cca0a snap=2a0acb4b9448
3 acquire none-waiting mem=2a3b387cca0a snap=2a0acb4b9448
4 acquire 0.1@root/a/a+1 mem=4a4683015562 snap=f85644f13a06
5 acquire none-waiting mem=4a4683015562 snap=f85644f13a06
6 admit 0.2@root/a/a+3 mem=240f62d41c7e snap=6bf519032f06
7 acquire 0.3@root/b+4 mem=a1cd81cd9ea3 snap=48a373676e57
8 admit 0.4@root/b+2 mem=5b963590c7f9 snap=a0d33d283d60
9 reload applied=5 refusals=0 mem=5b963590c7f9 snap=5070aae982cc
10 shrink 0.3 done 0/0/0 mem=5b963590c7f9 snap=8026393dd586
11 shrink 0.3 done 0/0/0 mem=5b963590c7f9 snap=2df651287905
12 acquire 0.5@root/a/a+4 mem=19c144c39d31 snap=ea7dd531f5ea
13 reload applied=2 refusals=0 mem=19c144c39d31 snap=7da5843d6304
14 acquire none-waiting mem=19c144c39d31 snap=7da5843d6304
15 acquire 0.6@root/a/a+1 mem=e4799d10ba4a snap=661655269758
16 shrink 0.5 done 0/0/0 mem=e4799d10ba4a snap=b850e835e365
17 restart 1 (98) mem=e4799d10ba4a snap=4d19830fe5c4
18 preview root/b mem=e4799d10ba4a snap=4d19830fe5c4
19 complete 0.5 done 3/1/0 mem=34a65290481f snap=88153bae7e4f
20 extend 0.1 done 0/0/0 mem=1eef4123da49 snap=3aebaf34701f
21 acquire 1.0@root/a/a+3 mem=31cd77810d48 snap=bc3537eabcaf
22 acquire 1.1@root/a/a+2 mem=e9e387a50e01 snap=1ddd915e08bd
23 acquire 1.2@root/a/a+1 mem=10867dcdbd30 snap=0a50a0c15436
24 line 633fe6456fa3 mem=10867dcdbd30 snap=0a50a0c15436
25 extend 1.1 done 0/0/0 mem=8c11ea11c170 snap=2a9a011018f3
26 complete 1.2 done 5/4/0 mem=e7803c0bff69 snap=95ec4605a36d
27 acquire 1.3@root/b+2 mem=5bf7de549973 snap=fbd135a1315e
28 restart 2 (97) mem=5bf7de549973 snap=459742d122d5
29 complete 1.3 done 5/3/0 mem=42d8fb9c4017 snap=cc4209abda92
30 cancel done 0/0/0 mem=42d8fb9c4017 snap=e4784a239df0
31 acquire 2.0@root/f+4 mem=5143e5c4aa46 snap=f7687b1b74d1
32 complete 1.1 done 5/0/0 mem=5143e5c4aa46 snap=f89e0da3d046
33 acquire 2.1@root/a/a+4 mem=d405cd432a7d snap=edfd7c933f5a
34 line ccadbcbfef34 mem=d405cd432a7d snap=edfd7c933f5a
35 complete 2.1 done 0/0/0 mem=d405cd432a7d snap=2b79f3151565
36 extend 0.2 done 0/0/0 mem=3b832eadd0cf snap=8fa4616d6ad0
37 complete 2.0 done 6/2/0 mem=576572e20a87 snap=15ea1e0afe8e
38 acquire 2.2@root/f+1 mem=dcf94b3e26c9 snap=373b092e49b3
39 extend 0.2 done 0/0/0 mem=65ee9653029e snap=a9b15bcf537e
40 acquire 2.3@root/b+3 mem=f295eaae8065 snap=8b8bf88d9a05
41 churn none mem=f295eaae8065 snap=8b8bf88d9a05
42 admit 2.4@root/a/a+3 mem=18cde7f58c72 snap=fb10610ee78c
43 shrink 0.1 done 0/0/0 mem=18cde7f58c72 snap=e4949cbf1c2c
44 complete 0.3 done 3/2/0 mem=ab48a5a77260 snap=5ca65808d247
45 acquire 2.5@root/b+1 mem=5e92f67c5e48 snap=069f6d69564c
46 admit 2.6@root/b+2 mem=1f4dcd98e6cc snap=d86486f24b7a
47 acquire 2.7@root/b+1 mem=56fe72cdb7ea snap=dfb438e6b724
48 acquire 2.8@root/b+3 mem=5da6f52a28fb snap=c9cbfa67fa22
49 churn none mem=5da6f52a28fb snap=c9cbfa67fa22
50 acquire 2.9@root/f+2 mem=ab3698331044 snap=79974b1636d7
51 acquire 2.10@root/b+2 mem=296d2e309889 snap=aa2aad52b565
52 complete 2.9 done 4/2/0 mem=c2ddc36d7bec snap=0177c11690f6
53 complete 2.3 done 0/0/0 mem=c2ddc36d7bec snap=f70e85ef1f2e
54 restart 3 (99) mem=c2ddc36d7bec snap=2d6c01f6da1e
55 churn none mem=c2ddc36d7bec snap=2d6c01f6da1e
56 complete 0.4 done 3/1/0 mem=03037ed5b185 snap=6e67d16a286c
57 reload applied=4 refusals=0 mem=03037ed5b185 snap=d108d0f7251b
58 complete 0.1 done 5/3/0 mem=57091e94a78e snap=c65586781add
59 acquire 3.0@root/f+1 mem=b239e435ef98 snap=5f1a29fef046
60 acquire 3.1@root/a/a+1 mem=0fbf21bfefee snap=79cb3389297b
61 acquire 3.2@root/b+1 mem=08adb2475548 snap=dc454f237c1c
62 reload applied=6 refusals=0 mem=08adb2475548 snap=fb79996282b7
63 acquire 3.3@root/a/a+3 mem=34496acd3738 snap=df7562183963
64 line eabe5cbd412d mem=34496acd3738 snap=df7562183963
65 acquire 3.4@root/i+3 mem=ee985b4dbb6b snap=3fd41b526b8b
66 acquire 3.5@root/i+3 mem=8e70a8079b85 snap=6f97a0b50845
67 acquire 3.6@root/i+4 mem=3b2d38b1ea32 snap=fd3a020f7423
68 line 8f647bf2c224 mem=3b2d38b1ea32 snap=fd3a020f7423
69 complete 0.2 done 0/0/0 mem=3b2d38b1ea32 snap=2bc424b12664
70 acquire 3.7@root/i+1 mem=4d9463e38bda snap=4f92ac78d709
71 acquire 3.8@root/i+4 mem=a3ace0589f5a snap=cde4212c40fb
72 acquire 3.9@root/i+3 mem=1f419d6856e0 snap=8cd5cc3b2773
73 shrink 3.3 done 0/0/0 mem=1f419d6856e0 snap=5ae0a4c10255
74 acquire 3.10@root/i+1 mem=7e0180847cbf snap=2837e5633ffc
75 shrink 2.8 done 0/0/0 mem=7e0180847cbf snap=5e2a6aed25e3
76 acquire none-waiting mem=7e0180847cbf snap=5e2a6aed25e3
77 admit 3.11@root/f+3 mem=9417add4b20b snap=fbfe2573d9b5
78 acquire none-waiting mem=9417add4b20b snap=fbfe2573d9b5
79 churn none mem=9417add4b20b snap=fbfe2573d9b5
80 complete 3.7 done 3/2/0 mem=788afc99fd8a snap=7badc40696d3
81 acquire 3.12@root/i+1 mem=5684f5107660 snap=cfab13d525db
82 admit 3.13@root/a/a+2 mem=c4933a31e862 snap=96a1a8e13271
83 cancel done 0/0/0 mem=c4933a31e862 snap=a3c3b325e2ee
84 complete 3.2 done 3/2/0 mem=e736d5e79ee4 snap=95ef39b5ae1e
85 acquire 3.14@root/i+3 mem=bc3a6b9c7649 snap=af68f74603df
86 shrink 2.8 done 0/0/0 mem=bc3a6b9c7649 snap=70bb2c8adec8
87 restart 4 (97) mem=bc3a6b9c7649 snap=7242ac215ec6
88 complete 3.12 done 2/1/0 mem=c599a5508e26 snap=dbe178f305cc
89 acquire 4.0@root/a/a+3 mem=8f8176144c77 snap=77ade39ec0f5
90 cancel done 0/0/0 mem=8f8176144c77 snap=38279475da4b
91 complete 3.14 done 5/2/0 mem=705740e7867d snap=570f2b316ed9
92 acquire 4.1@root/a/a+2 mem=52fa16a8925c snap=a058045cf6c3
93 acquire 4.2@root/f+1 mem=48c544eb3e68 snap=e3cf1a23fdd9
94 cancel done 0/0/0 mem=48c544eb3e68 snap=87278e2996ce
95 complete 2.4 done 2/0/0 mem=48c544eb3e68 snap=4e3711896765
96 churn none mem=48c544eb3e68 snap=4e3711896765
97 cancel done 0/0/0 mem=48c544eb3e68 snap=f9240df939d5
98 restart 5 (99) mem=48c544eb3e68 snap=d32694a68c1e
99 extend 3.3 done 0/0/0 mem=32e6ba8fb273 snap=f6aad6492e27
    """,
    """
0 churn none mem=8c132552e765 snap=7caaaacc8954
1 churn none mem=8c132552e765 snap=7caaaacc8954
2 acquire 0.0@root/a/b+4 mem=1a14ee5aa3c2 snap=0a948fae6cc2
3 complete 0.0 done 1/0/0 mem=1a14ee5aa3c2 snap=e835b6ec83aa
4 acquire 0.1@root/a/a+2 mem=5931659169e6 snap=1a1f85565041
5 cancel done 0/0/0 mem=5931659169e6 snap=b405fd198d5e
6 acquire 0.2@root/c+3 mem=dd939936ef62 snap=9f46bdce8fca
7 cancel done 0/0/0 mem=dd939936ef62 snap=83fa49505388
8 acquire 0.3@root/c+1 mem=dd939936ef62 snap=073c0a4648cb
9 complete 0.3 done 2/1/0 mem=2e15a5fb079d snap=75e6e2a16eb3
10 line 9ca9575b297e mem=2e15a5fb079d snap=75e6e2a16eb3
11 acquire 0.4@root/a/b+2 mem=8cf4e3641a3c snap=0734e0bf292f
12 acquire 0.5@root/b+4 mem=4c9b4267b4ad snap=89c71a04f593
13 complete 0.5 done 1/0/0 mem=4c9b4267b4ad snap=5ed95d0da350
14 acquire 0.6@root/a/a+2 mem=ac323354ad8c snap=a5f4f142e204
15 shrink 0.4 done 0/0/0 mem=ac323354ad8c snap=282038f2f37f
16 acquire 0.7@root/a/b+4 mem=a4091a0784e0 snap=ecb6452b4011
17 acquire 0.8@root/a/b+3 mem=89406c164807 snap=501baa96982d
18 churn none mem=89406c164807 snap=501baa96982d
19 acquire 0.9@root/c+3 mem=6768be41af59 snap=6224072f83a5
20 acquire 0.10@root/b+4 mem=481174b8f24c snap=f1d8926f3b40
21 shrink 0.9 done 0/0/0 mem=481174b8f24c snap=ab84d11a785d
22 line bd2b1c47337b mem=481174b8f24c snap=ab84d11a785d
23 acquire 0.11@root/c+1 mem=cb9f28664f47 snap=0fe39d01f0cc
24 complete 0.10 done 0/0/0 mem=cb9f28664f47 snap=5df6a19ef91d
25 complete 0.9 done 4/2/0 mem=481174b8f24c snap=a6094b582a1a
26 acquire 0.12@root/b+2 mem=ca50f279524b snap=4b01fae4b556
27 acquire 0.13@root/a/a+3 mem=fd69f8355e76 snap=807835420e37
28 extend 0.6 done 0/0/0 mem=2393d66adeb1 snap=5d58d71628ac
29 acquire 0.14@root/c+2 mem=7af8d1b0e49a snap=d4722c6ccf61
30 acquire 0.15@root/c+3 mem=7fa6279be14b snap=27a4f2c29731
31 complete 0.7 done 1/0/0 mem=7fa6279be14b snap=2342a0b925a1
32 complete 0.14 done 2/0/0 mem=7fa6279be14b snap=bbe352587ec6
33 acquire 0.16@root/a/b+2 mem=9b6b7e75c48c snap=b1209ca0c7e1
34 acquire 0.17@root/a/a+3 mem=d23b88d6699c snap=078976f71f3e
35 complete 0.17 done 3/0/0 mem=d23b88d6699c snap=dabe01c242dd
36 line e5bf0aff2055 mem=d23b88d6699c snap=dabe01c242dd
37 admit 0.18@root/a/b+1 mem=1eeeadc314bf snap=2869dab50215
38 churn none mem=1eeeadc314bf snap=2869dab50215
39 acquire 0.19@root/c+3 mem=8d38237f5f57 snap=c614ab81055b
40 reload applied=1 refusals=1 mem=8d38237f5f57 snap=b0628d621b69
41 acquire 0.20@root/c+3 mem=10ae30aa6ec5 snap=7aed54def300
42 complete 0.12 done 2/0/0 mem=10ae30aa6ec5 snap=3456e5b2a1dc
43 restart 1 (98) mem=10ae30aa6ec5 snap=d8e81c94720f
44 restart 2 (99) mem=10ae30aa6ec5 snap=179444b88ea2
45 complete 0.16 done 0/0/0 mem=10ae30aa6ec5 snap=82c0057fc782
46 extend 0.8 done 0/0/0 mem=3a4e36f2f9d1 snap=089f6c38e34b
47 complete 0.6 done 5/2/0 mem=55a308f80a96 snap=f3d2cf54021b
48 line 415a988e1924 mem=55a308f80a96 snap=f3d2cf54021b
49 acquire 2.0@root/a/b+3 mem=7453ef7a2177 snap=fbe60d462026
50 acquire 2.1@root/c+1 mem=d16dffc18082 snap=5e55bb6d7149
51 restart 3 (99) mem=d16dffc18082 snap=0214fe3e0cf6
52 complete 0.13 done 2/0/0 mem=d16dffc18082 snap=c3039e5e5459
53 acquire 3.0@root/c+1 mem=5665db81e291 snap=f3bf23390442
54 acquire 3.1@root/c+1 mem=8fe34fe172e8 snap=505b0d9ee608
55 acquire 3.2@root/b+3 mem=8f0e441155e1 snap=40e4017027d2
56 acquire 3.3@root/a/b+4 mem=ceed420be449 snap=7c4d7d718ec4
57 acquire 3.4@root/b+2 mem=c7a1462744e2 snap=a1a34dd02e46
58 acquire 3.5@root/c+1 mem=464e30df6a25 snap=e7589263e7a1
59 acquire 3.6@root/c+4 mem=af2fb6fa7426 snap=2d30c2a78343
60 complete 0.8 done 0/0/0 mem=af2fb6fa7426 snap=51857ec12356
61 acquire 3.7@root/a/b+3 mem=ad2f7695aa0b snap=9c2c93f0d656
62 acquire 3.8@root/a/b+3 mem=3c2bde5d6d9d snap=1f505425e01e
63 admit 3.9@root/b+2 mem=e527880245f0 snap=54ad53e93486
64 acquire 3.10@root/c+1 mem=26b081c23eae snap=4f72f7cb9930
65 acquire 3.11@root/c+1 mem=681124368738 snap=e8a2a399019d
66 admit 3.12@root/c+1 mem=f2390a3a6b45 snap=80404ffb4aa1
67 admit 3.13@root/b+2 mem=88b7e1fad87c snap=6aa6be7b6172
68 reload applied=8 refusals=0 mem=88b7e1fad87c snap=32814793542f
69 acquire 3.14@root/b+3 mem=bf2d38148bfb snap=14e05706bfba
70 shrink 2.0 done 0/0/0 mem=bf2d38148bfb snap=793a27cfa6b5
71 complete 3.6 done 2/0/0 mem=bf2d38148bfb snap=b31cc21bcc99
72 acquire 3.15@root/b+1 mem=85184187bc78 snap=8ba72e75a304
73 acquire 3.16@root/c+4 mem=207811d17b50 snap=51be7e2f6f7a
74 reload applied=4 refusals=2 mem=207811d17b50 snap=4278b7fa8173
75 shrink 3.4 done 0/0/0 mem=207811d17b50 snap=a3a4c0a43589
76 shrink 3.7 done 0/0/0 mem=207811d17b50 snap=74a8d9dd02cd
77 churn none mem=207811d17b50 snap=74a8d9dd02cd
78 acquire 3.17@root/b+2 mem=87aef86165ba snap=ba344174d329
79 acquire none-waiting mem=87aef86165ba snap=ba344174d329
80 reload applied=4 refusals=2 mem=87aef86165ba snap=72a154a4c04a
81 restart 4 (97) mem=87aef86165ba snap=aa3fdd5a23d6
82 restart 5 (97) mem=87aef86165ba snap=01e7e2afc83e
83 reload applied=6 refusals=2 mem=87aef86165ba snap=e29799d5ce48
84 acquire 5.0@root/c+2 mem=619d0bae7a48 snap=7a014272ebee
85 acquire 5.1@root/c+4 mem=5c560b8594eb snap=8859e622c644
86 acquire 5.2@root/c+1 mem=1c526465df88 snap=636b925d2805
87 acquire 5.3@root/b+2 mem=0aa0858a73b4 snap=b50364ca1fb9
88 extend 3.1 done 0/0/0 mem=6dc1b150f6a9 snap=4c068528403e
89 reload applied=4 refusals=2 mem=6dc1b150f6a9 snap=76322fd3d13e
90 acquire 5.4@root/c+1 mem=0f052ee31669 snap=8eea62c9fc1a
91 cancel done 0/0/0 mem=0f052ee31669 snap=79fb751597fe
92 acquire none-waiting mem=0f052ee31669 snap=79fb751597fe
93 complete 3.13 done 6/4/0 mem=611287414466 snap=34fd9b4c3eef
94 cancel done 0/0/0 mem=611287414466 snap=6a52ce4cfa53
95 acquire 5.5@root/f+2 mem=1aeea8b89517 snap=a53f819743ee
96 extend 3.5 done 0/0/0 mem=347e59c0655a snap=5f7d98adb601
97 acquire none-waiting mem=347e59c0655a snap=5f7d98adb601
98 cancel done 0/0/0 mem=347e59c0655a snap=5bf5cb5fc4f9
99 acquire 5.6@root/b+2 mem=52068f2753c5 snap=63c5a55059a0
    """,
    """
0 churn none mem=8c132552e765 snap=4d1510d6d3c6
1 acquire 0.0@root/b+1 mem=283e9c2d4691 snap=c448b79f31ec
2 complete 0.0 done 3/2/0 mem=70e895269935 snap=b0f4d83827cb
3 acquire 0.1@root/c/b+2 mem=de6431340594 snap=26623c670cfe
4 acquire 0.2@root/a+1 mem=fb1f38650fee snap=33af394afba2
5 acquire 0.3@root/c/c+4 mem=e2ae5f6f7b4f snap=481950870654
6 acquire 0.4@root/b+2 mem=fdf566b4e291 snap=063c3b1b3579
7 acquire 0.5@root/b+4 mem=9edc1d894a43 snap=71d8a823cf47
8 line 3514c3cd54c4 mem=9edc1d894a43 snap=71d8a823cf47
9 acquire 0.6@root/c/b+2 mem=4ff87e0cdfce snap=a361fc955002
10 acquire 0.7@root/c/b+4 mem=c6a956dd67d3 snap=6cba7e5d68fb
11 acquire 0.8@root/c/a/c+1 mem=9ad0d56800cf snap=05e04b917f85
12 preview root/c/a/a,root/c/b,root/c/a/c mem=9ad0d56800cf snap=05e04b917f85
13 reload applied=2 refusals=0 mem=9ad0d56800cf snap=05525d8d78de
14 churn none mem=9ad0d56800cf snap=05525d8d78de
15 churn none mem=9ad0d56800cf snap=05525d8d78de
16 churn none mem=9ad0d56800cf snap=05525d8d78de
17 acquire 0.9@root/c/a/c+3 mem=5fbb3ada7147 snap=1c7619fb5fc4
18 restart 1 (96) mem=5fbb3ada7147 snap=d1e64072ed69
19 complete 0.8 done 5/4/0 mem=09be6e7b8aa0 snap=555ec7832df7
20 acquire 1.0@root/b+2 mem=b22e51ef449b snap=9564b0fe8caf
21 preview root/b,root/b mem=b22e51ef449b snap=9564b0fe8caf
22 complete 0.9 done 1/0/0 mem=b22e51ef449b snap=096bb9f80bd5
23 complete 0.6 done 6/4/0 mem=d84b2cd191bd snap=e660bf985a49
24 acquire 1.1@root/c/a/c+1 mem=67dc3e6cd4ac snap=77c638238fa3
25 preview root/d,root/d mem=67dc3e6cd4ac snap=77c638238fa3
26 acquire 1.2@root/d+3 mem=52573090df79 snap=2acd88f457cf
27 acquire 1.3@root/c/a/b+4 mem=6c690b5805f5 snap=4845fab98aa0
28 reload applied=1 refusals=1 mem=6c690b5805f5 snap=782cd76494d1
29 cancel done 0/0/0 mem=6c690b5805f5 snap=60d8d7c80dc2
30 acquire 1.4@root/c/a/c+3 mem=7014710c2398 snap=60d07909b1c6
31 restart 2 (98) mem=7014710c2398 snap=5184fea94a3d
32 acquire 2.0@root/c/c+2 mem=a915d21a8df8 snap=6f5b45524dd9
33 acquire 2.1@root/c/c+1 mem=1e2dae481b9b snap=ec0d355aac30
34 acquire 2.2@root/a+3 mem=f80107a8c056 snap=6f191b526302
35 acquire 2.3@root/c/a/a+2 mem=1c5af2ff409b snap=505069f9cf3a
36 complete 1.3 done 0/0/0 mem=1c5af2ff409b snap=83f4d8f4398f
37 extend 1.0 PathDraining(edge=AttachmentId(value=root/b@4:1#0)) mem=1c5af2ff409b snap=83f4d8f4398f
38 admit 2.4@root/a+3 mem=2495a325a150 snap=8de951378b5e
39 acquire 2.5@root/c/a/c+2 mem=8f9e5784a2a3 snap=3def748af57f
40 acquire 2.6@root/c/a/c+1 mem=42a453801f58 snap=6ba255394adf
41 complete 0.2 done 0/0/0 mem=42a453801f58 snap=3a3035c43bab
42 acquire 2.7@root/c/a/a+1 mem=0a3af2090fa3 snap=7a8b58c72109
43 complete 0.1 done 0/0/0 mem=0a3af2090fa3 snap=0ce545a41219
44 churn none mem=0a3af2090fa3 snap=0ce545a41219
45 cancel done 0/0/0 mem=0a3af2090fa3 snap=4bd6e0fdc629
46 acquire 2.8@root/c/a/c+3 mem=09a523b0f321 snap=72fbcbdcc56f
47 complete 2.2 done 1/0/0 mem=09a523b0f321 snap=e7dc5d934a29
48 acquire 2.9@root/c/c+3 mem=b038c3cb04d2 snap=0e36a78cf86c
49 acquire 2.10@root/a+1 mem=f2e2effcf2a8 snap=fa62d4ad7988
50 acquire 2.11@root/c/a/c+3 mem=6437f7f40429 snap=01580799f4d4
51 preview root/c/a/b mem=6437f7f40429 snap=01580799f4d4
52 preview root/c/b,root/a,root/c/b mem=6437f7f40429 snap=01580799f4d4
53 churn none mem=6437f7f40429 snap=01580799f4d4
54 acquire 2.12@root/c/b+4 mem=1c1344569ec6 snap=5d8808220391
55 complete 2.8 done 6/3/0 mem=374d2584f8b7 snap=9d711006b6d5
56 acquire 2.13@root/c/c+4 mem=6a13c796c3d9 snap=1e1e15966cfa
57 complete 0.7 done 5/1/0 mem=249f2c938121 snap=8b40418339aa
58 acquire 2.14@root/c/c+3 mem=7ddfdb7a733f snap=9e6eb5dbfe61
59 preview root/c/c mem=7ddfdb7a733f snap=9e6eb5dbfe61
60 acquire 2.15@root/d+2 mem=faa1e144e3ad snap=5c8da443489c
61 complete 2.1 done 4/3/0 mem=997d5b2f4855 snap=fed4a0b2943d
62 acquire 2.16@root/c/b+1 mem=4d8060410faf snap=ed0e9f389d8a
63 churn none mem=4d8060410faf snap=ed0e9f389d8a
64 complete 2.14 done 3/0/0 mem=4d8060410faf snap=6d360d79ecc8
65 acquire 2.17@root/c/b+2 mem=417c95e57fe7 snap=b78308fedd2e
66 reload applied=1 refusals=2 mem=417c95e57fe7 snap=b2e8c355b463
67 acquire 2.18@root/c/b+1 mem=307f2fa9a427 snap=5339c54ababa
68 acquire 2.19@root/c/a/c+1 mem=bd6e07113402 snap=14f79ce274de
69 acquire 2.20@root/d+1 mem=912e9cb80e2f snap=61aa709e41d2
70 churn none mem=912e9cb80e2f snap=61aa709e41d2
71 cancel done 0/0/0 mem=912e9cb80e2f snap=99d52d82e43c
72 acquire 2.21@root/c/a/c+4 mem=1578d31d6b8b snap=1abd548f9964
73 cancel done 0/0/0 mem=1578d31d6b8b snap=602e48e125b1
74 cancel done 0/0/0 mem=1578d31d6b8b snap=a5862349ad71
75 complete 2.6 done 5/4/0 mem=39234d7bd621 snap=4cb05f806827
76 complete 2.16 done 4/3/0 mem=d502f1ce1a8c snap=352dbbb63a1e
77 acquire 2.22@root/a+2 mem=796e81e29731 snap=7d79ac5a6094
78 acquire 2.23@root/d+4 mem=2a8cc87bcff9 snap=cd1617f1e97e
79 extend 2.23 done 0/0/0 mem=20ec9b01cff4 snap=bc5a7d6d9d31
80 complete 1.1 done 0/0/0 mem=20ec9b01cff4 snap=4e8ff5ccf94d
81 admit 2.24@root/c/c+1 mem=569857d450d4 snap=1428209b758f
82 complete 2.21 done 2/0/0 mem=569857d450d4 snap=5fe408329e11
83 line 9c974033d461 mem=569857d450d4 snap=5fe408329e11
84 acquire 2.25@root/c/b+4 mem=62d141d920a4 snap=4f12d3e4fa28
85 shrink 2.22 done 0/0/0 mem=62d141d920a4 snap=f77b4d153e64
86 preview root/c/c mem=62d141d920a4 snap=f77b4d153e64
87 acquire 2.26@root/c/c+1 mem=753d634086dd snap=d1b9f3cb2f8d
88 complete 1.2 done 6/3/0 mem=0645c35ea4f3 snap=80c31c56f0e5
89 acquire 2.27@root/c/a/c+2 mem=c9cf4fcf594d snap=1e6c6adda339
90 acquire 2.28@root/c/c+2 mem=5157a740b761 snap=2eea16caaf39
91 complete 2.23 done 6/0/0 mem=5157a740b761 snap=59039a9e378f
92 reload applied=4 refusals=2 mem=5157a740b761 snap=80d9b79958a0
93 admit 2.29@root/c/c+3 mem=99e7e974ba87 snap=4a825fc1cdc1
94 restart 3 (98) mem=99e7e974ba87 snap=a48994e4e20f
95 acquire 3.0@root/c/b+3 mem=5cb0fbf9fa9d snap=70010b1cc36a
96 acquire 3.1@root/c/c+3 mem=a90a4e96a0f8 snap=51c7eb043d1d
97 acquire 3.2@root/d+1 mem=3cd97d22d5e0 snap=15893fb2f4ff
98 complete 2.28 done 3/1/0 mem=46f415fb6971 snap=15e304db1705
99 acquire 3.3@root/c/b+1 mem=e6650790edcd snap=5a7abdbdc1e4
    """,
)
